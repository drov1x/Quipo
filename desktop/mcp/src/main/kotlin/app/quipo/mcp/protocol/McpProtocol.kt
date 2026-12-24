package app.quipo.mcp.protocol

import app.quipo.sync.Json

/**
 * tools-only 的 MCP JSON-RPC 协议核心。
 *
 * 同一实例可同时服务 stdio 与 Streamable HTTP 宿主；它不持有会话状态。
 * 2025-11-25 走 initialize 握手（宿主自行记住协商结果），2026-07-28 每个请求
 * 通过 `params._meta` 携带协议版本。
 */
class McpProtocol(
    tools: List<McpTool>,
    private val serverInfo: ServerInfo = ServerInfo(),
    private val invoker: ToolInvoker? = null
) {

    private val toolsByName: Map<String, McpTool>

    init {
        require(tools.all { it.def.name.isNotBlank() }) { "Tool names must not be blank" }
        val duplicates = tools.groupBy { it.def.name }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Duplicate tool names: ${duplicates.joinToString()}" }
        toolsByName = tools.sortedBy { it.def.name }.associateBy { it.def.name }
    }

    /** 当前可用工具定义，按 name 字典序。 */
    fun toolDefs(): List<McpToolDef> = toolsByName.values.map { it.def }

    /**
     * 处理一条 JSON-RPC 请求。
     *
     * [rawBody] 是一个 JSON 对象：stdio 的一行，或 HTTP 的请求体。
     * 返回值 [ProtocolResponse.json] 为 null 表示通知/无需响应。
     */
    fun handle(rawBody: String, transport: TransportContext): ProtocolResponse {
        val parsed = try {
            Json.parse(rawBody)
        } catch (_: Exception) {
            return errorResponse(null, PARSE_ERROR, "Parse error", httpStatus = 400)
        }
        if (parsed !is Map<*, *>) {
            return errorResponse(null, INVALID_REQUEST, "Invalid Request: expected a JSON object", httpStatus = 400)
        }

        @Suppress("UNCHECKED_CAST")
        val request = parsed as Map<String, Any?>
        val idPresent = request.containsKey("id")
        val id = request["id"]
        if (idPresent && !isValidId(id)) {
            return errorResponse(
                null,
                INVALID_REQUEST,
                "Invalid Request: id must be a string, number, or null",
                httpStatus = 400
            )
        }
        if (request["jsonrpc"] != "2.0") {
            return errorResponse(id, INVALID_REQUEST, "Invalid Request: jsonrpc must be \"2.0\"", httpStatus = 400)
        }
        val method = request["method"] as? String
        if (method.isNullOrBlank()) {
            return errorResponse(id, INVALID_REQUEST, "Invalid Request: method must be a non-empty string", httpStatus = 400)
        }

        val params = when {
            !request.containsKey("params") -> emptyMap()
            request["params"] is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                request["params"] as Map<String, Any?>
            }
            else -> return if (idPresent) {
                errorResponse(id, INVALID_PARAMS, "Invalid params: expected an object")
            } else {
                noResponse()
            }
        }

        // notifications/initialized 是通知；其他无 id 的调用一律不执行、不响应。
        if (method == "notifications/initialized") return noResponse()
        if (!idPresent) return noResponse()

        return try {
            dispatch(id, method, params, transport)
        } catch (_: Exception) {
            // 协议层内部错误：不回显异常消息/堆栈。
            errorResponse(id, INTERNAL_ERROR, "Internal error")
        }
    }

    // ---------------------------------------------------------------------
    // 方法分发
    // ---------------------------------------------------------------------

    private fun dispatch(
        id: Any?,
        method: String,
        params: Map<String, Any?>,
        transport: TransportContext
    ): ProtocolResponse {
        if (method == "initialize") return handleInitialize(id, params, transport)

        val (version, versionError) = resolveVersion(id, method, params, transport)
        if (versionError != null) return versionError
        checkNotNull(version)

        return when (method) {
            "server/discover" -> {
                if (version != VERSION_2026_07_28) {
                    methodNotFound(id, method, version)
                } else {
                    success(
                        id,
                        linkedMapOf(
                            "protocolVersions" to SUPPORTED_VERSIONS,
                            "capabilities" to capabilities(),
                            "serverInfo" to serverInfoJson()
                        )
                    )
                }
            }
            "tools/list" -> success(id, mapOf("tools" to toolDefs().map { toolDefJson(it) }))
            "tools/call" -> handleToolsCall(id, params, transport, version)
            "ping" -> success(id, emptyMap<String, Any?>())
            else -> methodNotFound(id, method, version)
        }
    }

    private fun handleInitialize(
        id: Any?,
        params: Map<String, Any?>,
        transport: TransportContext
    ): ProtocolResponse {
        val requested = params["protocolVersion"] as? String
            ?: return errorResponse(id, INVALID_PARAMS, "Invalid params: protocolVersion is required")

        header(transport, HEADER_PROTOCOL_VERSION)?.let { headerVersion ->
            if (headerVersion !in SUPPORTED_VERSIONS) {
                return unsupportedVersion(id, headerVersion, transport)
            }
            if (headerVersion != requested) {
                return headerMismatch(
                    id,
                    "$HEADER_PROTOCOL_VERSION header ($headerVersion) does not match params.protocolVersion ($requested)"
                )
            }
        }

        if (requested !in SUPPORTED_VERSIONS) {
            return unsupportedVersion(id, requested, transport)
        }

        return success(
            id,
            linkedMapOf(
                "protocolVersion" to requested,
                "capabilities" to capabilities(),
                "serverInfo" to serverInfoJson()
            )
        )
    }

    private fun handleToolsCall(
        id: Any?,
        params: Map<String, Any?>,
        transport: TransportContext,
        version: String
    ): ProtocolResponse {
        val name = params["name"] as? String
            ?: return errorResponse(id, INVALID_PARAMS, "Invalid params: name is required and must be a string")
        val arguments = when (val raw = params["arguments"]) {
            null -> emptyMap()
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                raw as Map<String, Any?>
            }
            else -> return errorResponse(id, INVALID_PARAMS, "Invalid params: arguments must be an object")
        }

        val tool = toolsByName[name]
            ?: return errorResponse(id, INVALID_PARAMS, "Invalid params: unknown tool \"$name\"")

        val clientInfo = clientInfo(params)
        val ctx = ToolContext(
            requestId = idToString(id),
            protocolVersion = version,
            nowMillis = transport.nowMillis,
            zone = transport.zone,
            clientName = clientInfo?.first ?: transport.clientName,
            clientVersion = clientInfo?.second ?: transport.clientVersion
        )

        val outcome = invoker?.invoke(tool, arguments, ctx) ?: executeTool(tool, arguments, ctx)
        return when (outcome) {
            is ToolCallOutcome.Success -> {
                val result = linkedMapOf<String, Any?>(
                    "ok" to true,
                    "data" to outcome.data,
                    "meta" to resultMeta(ctx)
                )
                success(id, structuredToolResult(result, isError = false))
            }

            is ToolCallOutcome.InvalidArguments ->
                errorResponse(id, INVALID_PARAMS, "Invalid params: ${outcome.message}")

            is ToolCallOutcome.ToolError -> toolError(
                id,
                McpToolException(outcome.code, outcome.message ?: outcome.code, outcome.retryable, outcome.details),
                ctx
            )

            is ToolCallOutcome.InternalError -> internalToolError(id, ctx)
        }
    }

    /** 默认执行器（stdio 等未注入共享管线的宿主）：校验 schema 后调用工具并映射异常。 */
    private fun executeTool(
        tool: McpTool,
        arguments: Map<String, Any?>,
        ctx: ToolContext
    ): ToolCallOutcome {
        try {
            JsonSchemaValidator.validate(tool.def.inputSchema, arguments)
        } catch (e: JsonSchemaValidationException) {
            return ToolCallOutcome.InvalidArguments(e.message ?: "invalid arguments")
        }
        return try {
            ToolCallOutcome.Success(tool.call(arguments, ctx))
        } catch (e: McpToolException) {
            ToolCallOutcome.ToolError(e.code, e.message, e.retryable, e.details)
        } catch (_: Exception) {
            ToolCallOutcome.InternalError("Exception")
        }
    }

    // ---------------------------------------------------------------------
    // 版本与 HTTP 头
    // ---------------------------------------------------------------------

    private fun resolveVersion(
        id: Any?,
        method: String,
        params: Map<String, Any?>,
        transport: TransportContext
    ): Pair<String?, ProtocolResponse?> {
        val meta = when (val raw = params["_meta"]) {
            null -> emptyMap()
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                raw as Map<String, Any?>
            }
            else -> return null to errorResponse(id, INVALID_PARAMS, "Invalid params: _meta must be an object")
        }

        val metaVersion = when (val raw = meta[META_PROTOCOL_VERSION]) {
            null -> null
            is String -> raw
            else -> return null to errorResponse(
                id,
                INVALID_PARAMS,
                "Invalid params: $META_PROTOCOL_VERSION must be a string"
            )
        }
        val headerVersion = header(transport, HEADER_PROTOCOL_VERSION)

        val version = when {
            metaVersion != null -> metaVersion
            headerVersion != null -> headerVersion
            method == "server/discover" -> return null to errorResponse(
                id,
                INVALID_PARAMS,
                "Missing _meta $META_PROTOCOL_VERSION for $VERSION_2026_07_28 request"
            )
            else -> VERSION_2025_11_25
        }

        if (version !in SUPPORTED_VERSIONS) {
            return null to unsupportedVersion(id, version, transport)
        }

        if (version == VERSION_2026_07_28) {
            if (metaVersion == null) {
                return null to errorResponse(
                    id,
                    INVALID_PARAMS,
                    "Missing _meta $META_PROTOCOL_VERSION for $VERSION_2026_07_28 request"
                )
            }
            validate2026Headers(id, method, params, transport, version)?.let { error ->
                return null to error
            }
        } else if (headerVersion != null) {
            if (headerVersion !in SUPPORTED_VERSIONS) {
                return null to unsupportedVersion(id, headerVersion, transport)
            }
            if (metaVersion != null && metaVersion != headerVersion) {
                return null to headerMismatch(
                    id,
                    "$HEADER_PROTOCOL_VERSION header ($headerVersion) does not match body version ($metaVersion)"
                )
            }
        }

        return version to null
    }

    private fun validate2026Headers(
        id: Any?,
        method: String,
        params: Map<String, Any?>,
        transport: TransportContext,
        version: String
    ): ProtocolResponse? {
        if (transport.kind != TransportKind.HTTP) return null

        val headerVersion = header(transport, HEADER_PROTOCOL_VERSION)
            ?: return headerMismatch(id, "missing required header $HEADER_PROTOCOL_VERSION")
        if (headerVersion != version) {
            return headerMismatch(
                id,
                "$HEADER_PROTOCOL_VERSION header ($headerVersion) does not match body version ($version)"
            )
        }

        val headerMethod = header(transport, HEADER_METHOD)
            ?: return headerMismatch(id, "missing required header $HEADER_METHOD")
        if (headerMethod != method) {
            return headerMismatch(id, "$HEADER_METHOD header ($headerMethod) does not match method ($method)")
        }

        val nameValue = params["name"] ?: params["uri"]
        if (nameValue != null) {
            if (nameValue !is String) {
                return errorResponse(id, INVALID_PARAMS, "Invalid params: name/uri must be a string")
            }
            val headerName = header(transport, HEADER_NAME)
                ?: return headerMismatch(id, "missing required header $HEADER_NAME")
            if (headerName != nameValue) {
                return headerMismatch(
                    id,
                    "$HEADER_NAME header ($headerName) does not match params.name/params.uri ($nameValue)"
                )
            }
        }
        return null
    }

    private fun header(transport: TransportContext, name: String): String? {
        if (transport.kind != TransportKind.HTTP) return null
        return transport.headers.entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
    }

    // ---------------------------------------------------------------------
    // 结果与错误
    // ---------------------------------------------------------------------

    private fun success(id: Any?, result: Any?): ProtocolResponse =
        ProtocolResponse(
            Json.write(
                linkedMapOf(
                    "jsonrpc" to "2.0",
                    "id" to id,
                    "result" to result
                )
            )
        )

    private fun errorResponse(
        id: Any?,
        code: Int,
        message: String,
        data: Any? = null,
        httpStatus: Int = 200
    ): ProtocolResponse {
        val error = linkedMapOf<String, Any?>("code" to code, "message" to message)
        if (data != null) error["data"] = data
        return ProtocolResponse(
            Json.write(
                linkedMapOf(
                    "jsonrpc" to "2.0",
                    "id" to id,
                    "error" to error
                )
            ),
            httpStatus = httpStatus
        )
    }

    private fun noResponse(): ProtocolResponse = ProtocolResponse(null)

    private fun methodNotFound(id: Any?, method: String, version: String): ProtocolResponse =
        errorResponse(id, METHOD_NOT_FOUND, "Method not found: $method (protocol $version)")

    private fun unsupportedVersion(
        id: Any?,
        version: String,
        transport: TransportContext
    ): ProtocolResponse = errorResponse(
        id,
        UNSUPPORTED_PROTOCOL_VERSION,
        "Unsupported protocol version: $version",
        data = mapOf("supported" to SUPPORTED_VERSIONS),
        httpStatus = if (transport.kind == TransportKind.HTTP) 400 else 200
    )

    private fun headerMismatch(id: Any?, detail: String): ProtocolResponse =
        errorResponse(id, INVALID_REQUEST, "HeaderMismatch: $detail", httpStatus = 400)

    private fun toolError(id: Any?, error: McpToolException, ctx: ToolContext): ProtocolResponse {
        val errorJson = linkedMapOf<String, Any?>(
            "code" to error.code,
            "message" to (error.message ?: error.code),
            "retryable" to error.retryable
        )
        error.details?.let { errorJson["details"] = it }
        val result = linkedMapOf<String, Any?>(
            "ok" to false,
            "error" to errorJson,
            "meta" to resultMeta(ctx)
        )
        return success(id, structuredToolResult(result, isError = true))
    }

    private fun internalToolError(id: Any?, ctx: ToolContext): ProtocolResponse {
        val result = linkedMapOf<String, Any?>(
            "ok" to false,
            "error" to linkedMapOf<String, Any?>(
                "code" to "INTERNAL",
                "message" to "Internal tool error",
                "retryable" to false
            ),
            "meta" to resultMeta(ctx)
        )
        return success(id, structuredToolResult(result, isError = true))
    }

    private fun structuredToolResult(result: Map<String, Any?>, isError: Boolean): Map<String, Any?> =
        linkedMapOf(
            "content" to listOf(
                linkedMapOf<String, Any?>(
                    "type" to "text",
                    "text" to Json.write(result)
                )
            ),
            "structuredContent" to result,
            "isError" to isError
        )

    private fun resultMeta(ctx: ToolContext): Map<String, Any?> = linkedMapOf(
        "requestId" to ctx.requestId,
        "serverTime" to ctx.nowMillis
    )

    private fun capabilities(): Map<String, Any?> =
        linkedMapOf("tools" to linkedMapOf<String, Any?>("listChanged" to false))

    private fun serverInfoJson(): Map<String, Any?> = linkedMapOf(
        "name" to serverInfo.name,
        "version" to serverInfo.version
    )

    private fun toolDefJson(def: McpToolDef): Map<String, Any?> = linkedMapOf(
        "name" to def.name,
        "title" to def.title,
        "description" to def.description,
        "inputSchema" to def.inputSchema,
        "outputSchema" to def.outputSchema,
        "annotations" to annotationsJson(def.annotations)
    )

    private fun annotationsJson(annotations: ToolAnnotations): Map<String, Any?> {
        val json = linkedMapOf<String, Any?>(
            "readOnlyHint" to annotations.readOnlyHint,
            "destructiveHint" to annotations.destructiveHint,
            "idempotentHint" to annotations.idempotentHint,
            "openWorldHint" to annotations.openWorldHint
        )
        annotations.title?.let { json["title"] = it }
        return json
    }

    private fun clientInfo(params: Map<String, Any?>): Pair<String?, String?>? {
        val meta = params["_meta"] as? Map<*, *> ?: return null
        val info = meta[META_CLIENT_INFO] as? Map<*, *> ?: return null
        return (info["name"] as? String) to (info["version"] as? String)
    }

    private fun isValidId(id: Any?): Boolean = id == null || id is String || id is Number

    private fun idToString(id: Any?): String = when (id) {
        null -> "null"
        is String -> id
        is Number -> id.toString()
        else -> id.toString()
    }

    companion object {
        const val VERSION_2025_11_25: String = "2025-11-25"
        const val VERSION_2026_07_28: String = "2026-07-28"

        /** 支持的协议版本，按「当前版本在前」排列，也用于 -32022 的 data.supported。 */
        val SUPPORTED_VERSIONS: List<String> = listOf(VERSION_2026_07_28, VERSION_2025_11_25)

        const val META_PROTOCOL_VERSION: String = "io.modelcontextprotocol/protocolVersion"
        const val META_CLIENT_CAPABILITIES: String = "io.modelcontextprotocol/clientCapabilities"
        const val META_CLIENT_INFO: String = "io.modelcontextprotocol/clientInfo"

        const val HEADER_PROTOCOL_VERSION: String = "MCP-Protocol-Version"
        const val HEADER_METHOD: String = "Mcp-Method"
        const val HEADER_NAME: String = "Mcp-Name"

        private const val PARSE_ERROR = -32700
        private const val INVALID_REQUEST = -32600
        private const val METHOD_NOT_FOUND = -32601
        private const val INVALID_PARAMS = -32602
        private const val INTERNAL_ERROR = -32603
        private const val UNSUPPORTED_PROTOCOL_VERSION = -32022
    }
}

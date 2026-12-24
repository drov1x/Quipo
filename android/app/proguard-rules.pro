# release 构建的 R8（混淆 + 资源压缩）规则。
#
# 依赖库自带 consumer rules，一般不需要在这里重复 keep：
# - Room（room-runtime）：生成类 AppDatabase_Impl 直接引用实体，列名是 SQL 字符串，不靠反射；
# - Compose / WorkManager / media3：AAR 内自带 consumer rules；
# - 四大组件由 AGP 根据 Manifest 生成 aapt_rules 自动保留，不靠反射查找。
#
# 本项目目前没有靠反射/类名加载的模型（JSON 都是手写 Map 解析），所以只需要保留
# 崩溃栈还原所需信息。后续若引入反射/序列化库，请在这里补最小 -keep 并写明原因。

# 保留行号与源文件名，release 崩溃栈可用 build/outputs/mapping/release/mapping.txt 还原
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

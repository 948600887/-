# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# 保留行号信息，方便崩溃分析
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ========== Kotlin 协程 / 反射 / 序列化 ==========
# kotlin-stdlib / kotlinx-coroutines 均自带 consumer rules，2027-01-02 依赖与构建审查
# 删掉整库 -keep（曾让 R8 无法裁剪/重命名整个 stdlib 与 coroutines，直接放大 dex）。
-dontwarn kotlinx.coroutines.**
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}

# ========== Room 数据库 ==========
# 只保留 Room 真正依赖反射/生成代码契约的范围（2027-01-02 收紧，原为
# `-keep class com.example.stockdiary.database.** { *; }` 整包 keep，连审计/维护工具类
# 和实体全部方法都被保留）：
# - RoomDatabase 子类（含生成的 StockDatabase_Impl，Room 按类名反射加载）；
# - 实体 / DAO / TypeConverter（生成代码与游标列映射契约）；
# - 枚举常量名：数据库存的是 name() 字符串（AssetType / TransactionType），不能混淆。
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class com.example.stockdiary.database.** { *; }
-keep @androidx.room.Dao interface com.example.stockdiary.database.** { *; }
-keep @androidx.room.TypeConverter class com.example.stockdiary.database.** { *; }
-keep class com.example.stockdiary.database.Converters { *; }
-keep enum com.example.stockdiary.database.** { *; }
-keep class androidx.sqlite.db.** { *; }
-dontwarn androidx.room.paging.**

# ========== Gson 序列化/反序列化 ==========
# Gson 自带 consumer rules；旧导出模块的 ExportData/ImportResult/ExportResult 与
# @SerializedName 规则指向的类全仓已不存在，2027-01-01 复审清理。
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes EnclosingMethod
-keepattributes InnerClasses

# ========== Compose / AndroidX ==========
# 去掉整库 keep（曾使 R8 对 compose/lifecycle/navigation 全关、直接放大 APK）：
# 三个库均随构件自带 consumer rules，只留 dontwarn。
-dontwarn androidx.compose.**

# ========== ViewModel Factory ==========
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}
-keep class * extends androidx.lifecycle.ViewModelProvider$Factory { *; }

# ========== OkHttp / Retrofit ==========
# OkHttp/okio 自带 consumer rules，整库 keep 已删（复审 P1-2），只留 dontwarn。
-dontwarn okhttp3.**
-dontwarn okio.**

# ========== JSpecify 注解（jsoup 1.17.2 引用，运行时缺失） ==========
# jsoup 1.17.x 起用 org.jspecify.annotations.NullMarked 标注包级空安全契约。
# 该注解是编译期依赖、不随 APK 分发，R8 全量模式默认把「引用缺失类」当错误。
# 注解类在运行期缺失无害（JVM 静默忽略找不到的注解），关掉这一类警告即可。
# 规则来自 AGP 生成的 app/build/outputs/mapping/release/missing_rules.txt，
# 未扩大化——只此一条，不整包 -dontwarn。
-dontwarn org.jspecify.annotations.NullMarked

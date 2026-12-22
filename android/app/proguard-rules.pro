# CrossClip R8 / ProGuard 混淆保护规则

# 独立 Shizuku/ADB 守护进程入口与全量保留
-keep class com.crossclip.app.shizuku.ClipShellDaemon { public static void main(java.lang.String[]); *; }

# Shizuku 反射调用与 API 类
-keepclassmembers class rikka.shizuku.Shizuku { *** newProcess(...); }
-keep class rikka.shizuku.** { *; }

# HiddenApiBypass 反射绕过
-keep class org.lsposed.hiddenapibypass.** { *; }

# 二维码扫码界面及 ZXing 离线库
-keep class com.crossclip.app.ui.QrScanActivity { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }

# 原生动效自定义 View 构造方法保留（供 XML LayoutInflater 反射创建）
-keep class com.crossclip.app.ui.motion.** {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public <init>(android.content.Context, android.util.AttributeSet, int, int);
}

# 常见传递依赖（Tink / OkHttp / 加密库）缺省警告抑制
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# release 包剥离低级别调试日志
-assumenosideeffects class android.util.Log { public static int d(...); public static int v(...); }

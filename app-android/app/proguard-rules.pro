# Release 开启 R8（minify + shrinkResources）。
# 原生 Compose 界面，没有 WebView / JS 桥；org.json 与 HttpURLConnection 都是系统类，不需要额外 keep。
# 下面保留崩溃堆栈里的行号，方便看日志定位。
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

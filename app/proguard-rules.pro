# Keep all application, transport, decoder and simulator code, including constructors.
# Shrink unused dependency code; preserve our stack traces for field diagnostics.
-keep class dev.rexton.** { *; }
-keepattributes SourceFile,LineNumberTable

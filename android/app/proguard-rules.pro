# Codice open source: niente offuscamento, così i rapporti di errore sono leggibili.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
# I metodi JNI devono mantenere nome e classe.
-keep class org.smsprivato.NativeCore { *; }

# Сохраняем номера строк в стектрейсах для отладки
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Аннотации и метаданные Kotlin
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Опциональные TLS-провайдеры OkHttp
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**

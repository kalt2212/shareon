# smbj (+ its asn-one under com.hierynomus): reflection for authenticator factories and mbassador event handlers.
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions
-keepclassmembers class * { @net.engio.mbassy.listener.Handler *; }

# BouncyCastle lightweight crypto (MD4/NTLM, AES-CMAC signing, AES-CCM/GCM encryption) is referenced directly
# by smbj's BCSecurityProvider, so R8 keeps what is used. Verified with an R8-shrunk JVM smoke test (README).

# Kerberos / JGSS is not on Android; smbj only uses NTLM here.
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.kerberos.**
-dontwarn com.sun.security.jgss.**
-dontwarn javax.el.**
-dontwarn org.bouncycastle.**
-dontwarn org.slf4j.**
-dontwarn net.engio.mbassy.**

# SFTP (sshj): the JCE BouncyCastle provider instantiates its algorithm classes by name, and sshj/eddsa load
# their factories reflectively. Without these keeps R8 strips them and key exchange fails at runtime.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class net.schmizz.** { *; }
-keep class net.i2p.crypto.eddsa.** { *; }
-dontwarn net.schmizz.**
-dontwarn net.i2p.crypto.eddsa.**
-dontwarn sun.security.x509.**

# FTP / FTPS (commons-net) and WebDAV (OkHttp ships its own consumer rules).
-dontwarn org.apache.commons.net.**
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

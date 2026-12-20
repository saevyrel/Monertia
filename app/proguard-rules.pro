# Monertia ProGuard / R8 规则
# 当前 release 构建默认 isMinifyEnabled = false；后续开启混淆时以下规则可保护 JNI、Room 与系统反射入口。

# ONNX Runtime Java/JNI 桥接
-keep class ai.onnxruntime.** { *; }

# Room 数据库实体、DAO 与迁移实现
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }

# 通知采集与反射读取 android.app.Person.getName()
-keepclassmembers class com.monertia.app.service.** { *; }

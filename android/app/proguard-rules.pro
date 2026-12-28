# Keep JNI native bridge methods and class name intact for libtinyasr_jni.so
-keep class com.urduvoice.keyboard.TinyAsrNative {
    *;
}
-keepclassmembers class com.urduvoice.keyboard.TinyAsrNative {
    native <methods>;
}

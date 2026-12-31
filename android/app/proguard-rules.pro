# WebRTC's native code looks its Java classes and methods up by name, which shrinking cannot see, and
# the library brings no rules of its own.
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
# Named by one method of the library that nothing calls, and not part of it.
-dontwarn org.jni_zero.JniZeroJni

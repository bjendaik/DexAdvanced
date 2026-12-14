# Shizuku instantiates the service by class name and DDC uses JNI symbol lookup.
-keep class com.nhb.sda.DisplayUserService { *; }
-keep class com.nhb.sda.DDCController { native <methods>; }

# UserService is instantiated by Shizuku via reflection; keep constructors and AIDL stubs.
-keep class com.shizuku.toolbox.service.ShellUserService { <init>(...); *; }
-keep class com.shizuku.toolbox.IShellService$Stub { *; }
-keep interface com.shizuku.toolbox.IShellService { *; }

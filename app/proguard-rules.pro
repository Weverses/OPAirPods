-dontwarn io.github.libxposed.annotation.**

# LSPosed loads this class by name from META-INF/xposed/java_init.list.
-keep class com.tlsu.pods.ColorPodsModule {
    public <init>();
    public void onModuleLoaded(io.github.libxposed.api.XposedModuleInterface$ModuleLoadedParam);
    public void onPackageReady(io.github.libxposed.api.XposedModuleInterface$PackageReadyParam);
}

# libcolorpods.so exports these JNI methods using their Java names.
-keep class com.tlsu.pods.NativeBridge {
    native <methods>;
}

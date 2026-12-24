package com.dada.appleweather;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class HookEntry implements IXposedHookLoadPackage {
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (Util.PKG_HELLO.equals(lpparam.packageName)) {
            Util.log("loading in Hello Weather process " + lpparam.processName);
            HelloHook.install(lpparam.classLoader);
        } else if (Util.PKG_SAMSUNG.equals(lpparam.packageName)) {
            Util.log("loading in Samsung weather process " + lpparam.processName);
            SamsungHook.install(lpparam.classLoader);
        }
    }
}

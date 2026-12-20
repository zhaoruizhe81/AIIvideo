package com.huangguo.mobile;

import android.app.Application;

public final class HuangGuoApp extends Application {
    @Override // android.app.Application
    public void onCreate() {
        super.onCreate();
        boolean mainProcess = isMainProcess();
        Report.install(this, mainProcess);
        installCrashReporter();
        NetworkChanges.observe(this);

        if (mainProcess) {
            Report.event("app", "app_open", null);
        }
    }

    /** 当前进程是不是主进程。读不到就按主进程算 —— 宁可多报一次，别漏整进程。 */
    private boolean isMainProcess() {
        java.io.BufferedReader reader = null;
        try {
            reader = new java.io.BufferedReader(new java.io.FileReader("/proc/self/cmdline"));
            String name = reader.readLine();
            return name == null || name.trim().equals(getPackageName());
        } catch (Throwable error) {
            return true;
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (java.io.IOException ignored) {
                }
            }
        }
    }

    /** 先记录未捕获异常，再交给系统处理。 */
    private void installCrashReporter() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                Report.crash(error, "uncaught");
            } catch (Throwable ignored) {}
            if (previous != null) {
                previous.uncaughtException(thread, error);
            } else {
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            }
        });
    }
}

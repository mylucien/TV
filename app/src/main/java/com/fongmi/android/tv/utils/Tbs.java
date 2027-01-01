package com.fongmi.android.tv.utils;

import com.tencent.smtt.sdk.QbSdk;

public class Tbs {

    public static void init() {
        // X5 内核已裁剪，嗅探固定使用系统 WebView
        QbSdk.forceSysWebView();
    }
}

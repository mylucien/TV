package com.fongmi.android.tv.utils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Channel;
import com.github.catvod.utils.Prefers;
import com.google.gson.reflect.TypeToken;

import java.util.LinkedHashMap;

/**
 * 记住每个频道上次播放成功的线路（按直播源 + 频道名），最多保留 500 条。
 */
public class LineMemory {

    private static final String KEY = "live_line_memory";
    private static final int MAX = 500;

    private static LinkedHashMap<String, String> map;

    private static LinkedHashMap<String, String> get() {
        if (map != null) return map;
        try {
            map = App.gson().fromJson(Prefers.getString(KEY), new TypeToken<LinkedHashMap<String, String>>() {}.getType());
        } catch (Exception ignored) {
        }
        return map = map == null ? new LinkedHashMap<>() : map;
    }

    private static String key(String live, Channel channel) {
        return live + "\n" + channel.getName();
    }

    private static void store() {
        Prefers.put(KEY, App.gson().toJson(get()));
    }

    public static void save(String live, Channel channel) {
        if (channel == null || channel.isOnly() || channel.getCurrent().isEmpty()) return;
        String key = key(live, channel);
        if (channel.getCurrent().equals(get().get(key))) return;
        get().remove(key);
        get().put(key, channel.getCurrent());
        while (get().size() > MAX) get().remove(get().keySet().iterator().next());
        store();
    }

    /**
     * @return true 表示已切换到记住的线路（且不是第一条），失败时应从第一条重新尝试
     */
    public static boolean restore(String live, Channel channel) {
        String url = get().get(key(live, channel));
        if (url == null) return false;
        channel.setLine(url);
        return channel.getLine() > 0 && url.equals(channel.getCurrent());
    }

    public static void forget(String live, Channel channel) {
        if (get().remove(key(live, channel)) != null) store();
    }
}

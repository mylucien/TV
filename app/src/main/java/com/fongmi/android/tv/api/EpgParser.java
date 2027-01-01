package com.fongmi.android.tv.api;

import android.net.Uri;
import android.util.Xml;

import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.Epg;
import com.fongmi.android.tv.bean.EpgData;
import com.fongmi.android.tv.bean.Group;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.utils.Download;
import com.fongmi.android.tv.utils.FileUtil;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Trans;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 流式 XMLTV 解析：单遍读取，只保留当前直播源频道的节目。
 * 支持时区（XMLTV 时间偏移 / 配置 timezone / epg 地址 serverTimeZone）、gzip 缓存刷新。
 * 替代旧的全量 Persister 方案，大 EPG 文件的耗时与内存占用大幅下降。
 */
public class EpgParser {

    private static final Pattern XML_TIME = Pattern.compile("(\\d{4}(?:\\d{2}){0,5})(?:\\s*(Z|UTC|GMT|[+-]\\d{2}:?\\d{2}))?");
    private static final DateTimeFormatter XML_DT = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT);
    private static final Comparator<EpgData> START_TIME = Comparator.comparingLong(EpgData::getStartTime);

    public static boolean start(Live live) throws Exception {
        String epg = live.getEpg();
        String path = Uri.parse(epg).getPath();
        if (path == null || (!path.endsWith(".xml") && !path.endsWith(".gz"))) return false;
        File file = Path.epg(Uri.parse(epg).getLastPathSegment());
        if (shouldDownload(file)) Download.create(epg, file).start();
        Map<String, Epg> epgMap = parse(readXmlFile(file, path.endsWith(".gz")), live, live.getZoneId());
        bind(live, epgMap);
        return true;
    }

    private static boolean shouldDownload(File file) {
        return !file.exists() || !isToday(file.lastModified());
    }

    private static File readXmlFile(File file, boolean gzip) throws Exception {
        if (!gzip) return file;
        File xml = Path.epg(file.getName().replace(".gz", ""));
        if (!xml.exists() || xml.lastModified() < file.lastModified()) FileUtil.extractGzip(file, xml);
        return xml;
    }

    private static boolean isToday(long millis) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(millis);
        return calendar.get(Calendar.YEAR) == Calendar.getInstance().get(Calendar.YEAR) && calendar.get(Calendar.DAY_OF_YEAR) == Calendar.getInstance().get(Calendar.DAY_OF_YEAR);
    }

    private static Map<String, Epg> parse(File xml, Live live, ZoneId zoneId) throws Exception {
        Map<String, List<Channel>> alias = aliasMap(live);
        Map<String, Epg> epgMap = new LinkedHashMap<>();
        Map<String, Set<Channel>> ids = new HashMap<>();
        Map<String, Set<EpgData>> seen = new HashMap<>();
        LocalDate today = LocalDate.now(zoneId);
        XmlPullParser parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        try (BufferedInputStream input = new BufferedInputStream(new FileInputStream(xml))) {
            parser.setInput(input, null);
            int type = parser.getEventType();
            String channel = null;
            String start = null;
            String stop = null;
            String title = null;
            String id = null;
            while (type != XmlPullParser.END_DOCUMENT) {
                if (type == XmlPullParser.START_TAG && "channel".equals(parser.getName())) {
                    id = emptyToNull(parser.getAttributeValue(null, "id"));
                } else if (type == XmlPullParser.START_TAG && "display-name".equals(parser.getName()) && id != null) {
                    List<Channel> found = alias.get(parser.nextText().trim());
                    if (found != null) ids.computeIfAbsent(id, k -> new LinkedHashSet<>()).addAll(found);
                } else if (type == XmlPullParser.END_TAG && "channel".equals(parser.getName())) {
                    id = null;
                } else if (type == XmlPullParser.START_TAG && "programme".equals(parser.getName())) {
                    channel = emptyToNull(parser.getAttributeValue(null, "channel"));
                    start = emptyToNull(parser.getAttributeValue(null, "start"));
                    stop = emptyToNull(parser.getAttributeValue(null, "stop"));
                    title = null;
                } else if (type == XmlPullParser.START_TAG && "title".equals(parser.getName()) && channel != null && (ids.containsKey(channel) || alias.containsKey(channel))) {
                    title = parser.nextText();
                } else if (type == XmlPullParser.END_TAG && "programme".equals(parser.getName()) && channel != null) {
                    Collection<Channel> targets = ids.containsKey(channel) ? ids.get(channel) : alias.get(channel);
                    if (targets != null && title != null) {
                        Instant from = parseInstant(start, zoneId);
                        Instant to = parseInstant(stop, zoneId);
                        if (from != null && isRelevant(from, to, today, zoneId)) {
                            EpgData data = new EpgData();
                            data.setTitle(Trans.s2t(title));
                            data.setStart(Instant.ofEpochMilli(from.toEpochMilli()).atZone(zoneId).format(HH_MM));
                            data.setEnd(to == null ? "" : Instant.ofEpochMilli(to.toEpochMilli()).atZone(zoneId).format(HH_MM));
                            data.setStartTime(from.toEpochMilli());
                            data.setEndTime(to == null ? from.toEpochMilli() : to.toEpochMilli());
                            for (Channel target : targets) {
                                Epg epg = epgMap.computeIfAbsent(target.getTvgName(), key -> Epg.create(key, today.format(DATE)));
                                if (seen.computeIfAbsent(target.getTvgName(), key -> new HashSet<>()).add(data)) epg.getList().add(data);
                            }
                        }
                    }
                    channel = start = stop = title = null;
                }
                type = parser.next();
            }
        }
        for (Epg epg : epgMap.values()) epg.getList().sort(START_TIME);
        return epgMap;
    }

    private static Map<String, List<Channel>> aliasMap(Live live) {
        Map<String, List<Channel>> map = new LinkedHashMap<>();
        for (Group group : live.getGroups()) {
            for (Channel channel : group.getChannel()) {
                for (String key : new String[]{channel.getTvgName(), channel.getName()}) {
                    if (key.isEmpty()) continue;
                    List<Channel> list = map.computeIfAbsent(key, k -> new ArrayList<>());
                    if (!list.contains(channel)) list.add(channel);
                }
            }
        }
        return map;
    }

    private static Instant parseInstant(String source, ZoneId zoneId) {
        try {
            java.util.regex.Matcher matcher = XML_TIME.matcher(source.trim());
            if (!matcher.matches()) return null;
            LocalDateTime date = LocalDateTime.parse(matcher.group(1) + "0101000000".substring(matcher.group(1).length() - 4), XML_DT);
            String offset = matcher.group(2);
            if (offset == null) return date.atZone(zoneId).toInstant();
            if (offset.equals("UTC") || offset.equals("GMT")) return date.atOffset(ZoneOffset.UTC).toInstant();
            return date.atOffset(ZoneOffset.of(offset)).toInstant();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isRelevant(Instant from, Instant to, LocalDate today, ZoneId zoneId) {
        LocalDate startDay = from.atZone(zoneId).toLocalDate();
        LocalDate endDay = (to == null ? from : to).atZone(zoneId).toLocalDate();
        return startDay.equals(today) || endDay.equals(today);
    }

    private static void bind(Live live, Map<String, Epg> epgMap) {
        for (Group group : live.getGroups()) {
            for (Channel channel : group.getChannel()) {
                Epg epg = epgMap.get(channel.getTvgName());
                if (epg == null) epg = epgMap.get(channel.getName());
                if (epg != null) channel.setData(epg);
            }
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}

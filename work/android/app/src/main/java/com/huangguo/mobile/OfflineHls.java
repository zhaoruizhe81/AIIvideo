package com.huangguo.mobile;

import com.huangguo.mobile.OfflineTransfer.Failure;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;

/** 只从点播清单提取受支持的字段。远端文本、标题和 URI 一律不复制到本地清单。 */
final class OfflineHls {
    private static final Pattern ATTRIBUTE = Pattern.compile(
            "([A-Z0-9-]+)=(?:\"([^\"]*)\"|'([^']*)'|([^,\"']+))(?:,|$)");
    private static final Pattern DURATION = Pattern.compile("[0-9]{1,6}(?:\\.[0-9]{1,12})?");
    private static final Pattern RESOLUTION = Pattern.compile("[0-9]{1,5}[xX]([0-9]{1,5})");
    private static final int MAX_PARTS = 12000;

    static final class Part {
        final HttpUrl url;
        final String name;

        Part(HttpUrl url, String name) {
            this.url = url;
            this.name = name;
        }
    }

    private static final class Variant {
        final HttpUrl url;
        final long bandwidth;

        Variant(HttpUrl url, long bandwidth) {
            this.url = url;
            this.bandwidth = bandwidth;
        }
    }

    final String identity;
    final List<Part> parts = new ArrayList<>();
    private final TreeMap<Integer, Variant> variants = new TreeMap<>(Collections.reverseOrder());
    private final StringBuilder local = new StringBuilder();
    private boolean fragmented;
    private int target = 1;
    private int urlBytes;

    private OfflineHls(String identity) {
        this.identity = identity;
    }

    boolean master() {
        return !variants.isEmpty();
    }

    Iterable<Integer> heights() {
        return variants.keySet();
    }

    HttpUrl select(int height) throws Failure {
        Variant variant = height == 0 ? variants.firstEntry().getValue() : variants.get(height);
        if (variant == null) throw new Failure("所选清晰度已失效，请重新选择");
        return variant.url;
    }

    String playlist() {
        return "#EXTM3U\n#EXT-X-VERSION:" + (fragmented ? 6 : 3)
                + "\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-TARGETDURATION:" + target + "\n"
                + local + "#EXT-X-ENDLIST\n";
    }

    static OfflineHls parse(HttpUrl base, String text) throws IOException {
        // 媒体序号、绝对基址等也参与版本判断，不能只比较重写后的本地文件名。
        OfflineHls result = new OfflineHls(OfflineTransfer.hash(base + "\n" + text));
        BufferedReader input = new BufferedReader(new StringReader(text));
        String first = input.readLine();
        if (!"#EXTM3U".equals(first) && !"\ufeff#EXTM3U".equals(first)) throw invalid();
        Map<String, String> stream = null;
        String duration = null;
        boolean ended = false;
        int segments = 0, streams = 0;
        String line;
        while ((line = input.readLine()) != null) {
            if (line.length() > 8192) throw invalid();
            line = line.trim();
            if (line.isEmpty() || (line.startsWith("#") && !line.startsWith("#EXT"))) continue;
            if (ended) throw invalid();
            if (!line.startsWith("#")) {
                HttpUrl url = result.resolve(base, line);
                if (stream != null) {
                    if (++streams > 128) throw invalid();
                    result.addVariant(url, stream);
                    stream = null;
                } else {
                    if (duration == null) throw invalid();
                    result.local.append("#EXTINF:").append(duration).append(",\n")
                            .append(result.addPart(url, result.fragmented ? ".m4s" : ".ts")).append('\n');
                    duration = null;
                    segments++;
                }
                continue;
            }
            if (line.equals("#EXT-X-KEY:METHOD=NONE")) continue;
            if (line.startsWith("#EXT-X-KEY") || line.startsWith("#EXT-X-SESSION-KEY")) {
                throw new Failure("暂不支持下载加密视频");
            }
            if (stream != null || duration != null) throw invalid();
            int colon = line.indexOf(':');
            String tag = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            switch (tag) {
                case "#EXT-X-STREAM-INF":
                    if (!result.parts.isEmpty() || value.isEmpty()) throw invalid();
                    stream = attributes(value);
                    break;
                case "#EXT-X-MEDIA":
                    if (attributes(value).containsKey("URI")) {
                        throw new Failure("暂不支持下载含独立音轨或字幕的清单");
                    }
                    break;
                case "#EXTINF":
                    if (result.master()) throw invalid();
                    int comma = value.indexOf(',');
                    duration = comma < 0 ? value : value.substring(0, comma);
                    if (!DURATION.matcher(duration).matches()) throw invalid();
                    double seconds = Double.parseDouble(duration);
                    if (seconds <= 0) throw invalid();
                    result.target = Math.max(result.target, (int) Math.ceil(seconds));
                    break;
                case "#EXT-X-MAP":
                    Map<String, String> map = attributes(value);
                    if (result.master() || map.size() != 1 || !map.containsKey("URI")) throw unsupported();
                    HttpUrl init = result.resolve(base, map.get("URI"));
                    result.fragmented = true;
                    result.local.append("#EXT-X-MAP:URI=\"").append(result.addPart(init, ".mp4"))
                            .append("\"\n");
                    break;
                case "#EXT-X-DISCONTINUITY":
                    result.local.append("#EXT-X-DISCONTINUITY\n");
                    break;
                case "#EXT-X-ENDLIST":
                    if (colon >= 0 || result.master()) throw invalid();
                    ended = true;
                    break;
                case "#EXT-X-PLAYLIST-TYPE":
                    if (!value.equals("VOD")) throw new Failure("仅支持下载已结束的点播视频");
                    break;
                case "#EXT-X-VERSION":
                case "#EXT-X-TARGETDURATION":
                case "#EXT-X-MEDIA-SEQUENCE":
                case "#EXT-X-DISCONTINUITY-SEQUENCE":
                case "#EXT-X-INDEPENDENT-SEGMENTS":
                case "#EXT-X-PROGRAM-DATE-TIME":
                case "#EXT-X-START":
                case "#EXT-X-DATERANGE":
                case "#EXT-X-ALLOW-CACHE":
                    break;
                default:
                    throw unsupported();
            }
        }
        if (duration != null || stream != null) throw invalid();
        if (!result.master()) {
            if (!ended) throw new Failure("暂不支持下载直播或未结束的清单");
            if (segments == 0 || result.parts.get(result.parts.size() - 1).name.endsWith(".mp4")) throw invalid();
        } else if (result.variants.size() > 1) {
            result.variants.remove(0);
        }
        return result;
    }

    private void addVariant(HttpUrl url, Map<String, String> stream) throws Failure {
        String bandwidth = stream.getOrDefault("BANDWIDTH", "0");
        if (!bandwidth.matches("[0-9]{1,12}")) throw invalid();
        long rate = Long.parseLong(bandwidth);
        int height = 0;
        if (stream.containsKey("RESOLUTION")) {
            Matcher size = RESOLUTION.matcher(stream.get("RESOLUTION"));
            if (!size.matches()) throw invalid();
            height = Integer.parseInt(size.group(1));
            if (height == 0 || height > 16384) throw invalid();
        }
        Variant old = variants.get(height);
        if (old == null || rate > old.bandwidth) variants.put(height, new Variant(url, rate));
    }

    private String addPart(HttpUrl url, String extension) throws Failure {
        if (parts.size() >= MAX_PARTS) throw new Failure("视频分段过多");
        String name = "seg" + parts.size() + extension;
        parts.add(new Part(url, name));
        return name;
    }

    private HttpUrl resolve(HttpUrl base, String value) throws Failure {
        if (value.isEmpty() || value.contains("{$") || value.contains("\\")) throw invalid();
        HttpUrl url = base.resolve(value);
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty()) throw invalid();
        // 很长的基址和大量短相对路径相乘后，内存占用可能远大于原始清单。
        urlBytes += url.toString().length();
        if (urlBytes > 4 * 1024 * 1024) throw new Failure("视频清单过大");
        return url;
    }

    private static Map<String, String> attributes(String text) throws Failure {
        Map<String, String> values = new HashMap<>();
        Matcher item = ATTRIBUTE.matcher(text);
        int offset = 0;
        while (offset < text.length()) {
            if (!item.region(offset, text.length()).lookingAt()) throw invalid();
            String value = item.group(2);
            if (value == null) value = item.group(3);
            if (value == null) value = item.group(4);
            if (values.put(item.group(1), value) != null) throw invalid();
            offset = item.end();
        }
        return values;
    }

    private static Failure invalid() {
        return new Failure("视频清单格式错误");
    }

    private static Failure unsupported() {
        return new Failure("暂不支持下载此类视频清单");
    }
}

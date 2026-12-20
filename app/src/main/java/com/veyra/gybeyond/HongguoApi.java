package com.veyra.gybeyond;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 红果 App 内容接口（搜索 / 制作方资料），移植自上游 v0.31.271 的 HongguoApi。
 *
 * 和播放链路一样，这些接口都要 v5 签名；区别是它们用的是「全套头」
 * （argus / ladon / gorgon / medusa / helios），签名在 {@link HongguoV5#sign}。
 *
 * 一个关键约束：**身份必须现注册**。用固定的 device_id 调搜索，服务端一律回
 * HTTP 200 + 空正文（看起来像超时，其实是身份被拒）。所以这里和播放共用同一台
 * 落盘设备（{@link HongguoDirect#identity()}），注册一次用一周。
 *
 * 上游同文件里的 related / producer / comments / danmaku 本次未搬，只保留
 * 搜索与其制作方补齐（credits）以及封面工具 coverOf。
 */
final class HongguoApi {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(16, TimeUnit.SECONDS)
            .build();

    private static final String SEARCH =
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v";
    private static final String DETAIL =
            "https://api5-normal-sinfonlinec.fqnovel.com/reading/bookapi/multi-detail/v1/";

    private static final String[] VERSION_KEYS = {
            "version_code", "manifest_version_code", "update_version_code", "pv_player"};

    private static String deviceId = "";
    private static String installId = "";
    private static String clientId = "";

    private HongguoApi() { }

    /**
     * 匿名身份：和播放共用同一台落盘设备（{@link HongguoDirect#identity()}）。
     *
     * 以前这里 10 分钟重新注册一台，加上播放每集再注册两台，一天能造出上百台
     * 「刚出生就请求」的匿名设备 —— 上游对这种模式判得很死，取址直接回空正文。
     * 现在全应用只有一台设备，注册一次用一周。
     */
    static synchronized String[] identity() throws Exception {
        HongguoDirect.Device device = HongguoDirect.identity();
        deviceId = device.deviceId;
        installId = device.iid;
        clientId = device.cdid;
        return new String[]{deviceId, installId, clientId};
    }

    // ---------------- 搜索 ----------------

    /**
     * App 内搜索（tab_type 11 = 短剧）。一次请求拿全，比官网接口全，因为官网会混推荐、
     * 还会漏掉全集版（同一部剧第二季有 100 集版和 341 集版，官网只回一个）。
     */
    static JSONObject search(String keyword, int page) throws Exception {
        String[] who = identity();
        LinkedHashMap<String, String> values = versioned("72232", "7.2.2.32");
        values.put("iid", who[1]);
        values.put("device_id", who[0]);
        values.put("query", keyword);
        values.put("count", "20");
        values.put("offset", String.valueOf(Math.max(0, page - 1) * 20));
        values.put("tab_type", "11");
        values.put("bookshelf_search_plan", "4");
        values.put("use_correct", "true");
        values.put("user_is_login", "0");

        long now = System.currentTimeMillis();
        String text = execute(HongguoV5.sign(SEARCH, values, null, now), null);
        JSONObject root = parse(text, "搜索");
        if (root.optInt("code", -1) != 0) {
            throw new IOException("搜索接口暂不可用（" + root.optInt("code") + "）");
        }
        JSONArray tabs = root.optJSONArray("search_tabs");
        if (tabs == null) {
            JSONObject data = root.optJSONObject("data");
            tabs = data == null ? null : data.optJSONArray("search_tabs");
        }
        if (tabs == null) throw new IOException("搜索数据格式已变化");

        JSONObject tab = null;
        for (int i = 0; i < tabs.length(); i++) {
            JSONObject item = tabs.optJSONObject(i);
            if (item != null && item.optInt("tab_type") == 11) tab = item;
        }
        if (tab == null) throw new IOException("短剧搜索暂不可用");

        JSONArray cells = tab.optJSONArray("data");
        JSONArray items = new JSONArray();
        int rawTotal = 0;
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        String query = normalize(keyword);
        for (int i = 0; cells != null && i < cells.length(); i++) {
            JSONObject cell = cells.optJSONObject(i);
            if (cell == null) continue;
            List<JSONObject> rows = new ArrayList<>();
            rows.add(cell);
            JSONObject lynx = cell.optJSONObject("lynx_data");
            if (lynx == null) {
                try { lynx = new JSONObject(cell.optString("lynx_data", "")); } catch (Exception ignored) { }
            }
            JSONArray embedded = lynx == null ? null : lynx.optJSONArray("cell_data");
            for (int j = 0; embedded != null && j < embedded.length(); j++) {
                JSONObject row = embedded.optJSONObject(j);
                if (row != null) rows.add(row);
            }
            for (JSONObject row : rows) {
                Object raw = row.opt("video_data");
                List<JSONObject> videos = new ArrayList<>();
                if (raw instanceof JSONArray) {
                    JSONArray array = (JSONArray) raw;
                    for (int j = 0; j < array.length(); j++) {
                        JSONObject video = array.optJSONObject(j);
                        if (video != null) videos.add(video);
                    }
                } else if (raw instanceof JSONObject) {
                    videos.add((JSONObject) raw);
                }
                rawTotal += videos.size();
                for (JSONObject video : videos) {
                    String id = first(video, "series_id");
                    if (id.isEmpty()) id = row.optString("book_id");
                    if (id.isEmpty()) id = row.optString("search_result_id");
                    if (!id.matches("[0-9]{1,30}")) continue;
                    String title = first(video, "series_name", "series_title", "title");
                    if (title.isEmpty()) {
                        JSONObject highlight = row.optJSONObject("search_high_light");
                        JSONObject hlTitle = highlight == null ? null : highlight.optJSONObject("title");
                        if (hlTitle != null) title = hlTitle.optString("text", "");
                    }
                    if (title.isEmpty()) title = row.optString("cell_name", "");
                    if (title.isEmpty()) continue;
                    /* 官网/App 都会在结果尾部掺推荐；标题里没有查询词的一律丢掉。 */
                    if (!query.isEmpty() && !normalize(title).contains(query) && !isPinyin(query)) continue;
                    if (!seen.add(id)) continue;
                    int count = video.optInt("episode_cnt", 0);
                    /* 预约/待上线（content_type 1007，或 disable_play）不可播，搜索里直接剔掉：
                       用户要的是「聚宝仙盆之杂灵根才是真boss 的 16 季」，第 17 季是预约态。 */
                    if (video.optInt("content_type", 0) == 1007 || video.optBoolean("disable_play", false)) continue;
                    /* 官方系列键：同一 related_album_id 就是同一部剧，season_index 是官方季序号。
                       搜索响应里不一定带，带上了前端就不必再按标题猜。 */
                    long album = video.optLong("related_album_id", 0L);
                    if (album == 0L) album = video.optLong("album_id", 0L);
                    int seasonIndex = video.optInt("season_index", 0);
                    String seasonTag = "";
                    JSONObject tagInfo = video.optJSONObject("tag_info");
                    if (tagInfo != null) seasonTag = tagInfo.optString("text", "");
                    if (seasonTag.isEmpty() && seasonIndex > 0) seasonTag = "第" + seasonIndex + "季";
                    items.put(new JSONObject()
                            .put("id", id)
                            .put("title", title)
                            .put("cover", coverOf(video))
                            .put("description", first(video, "video_desc", "series_intro"))
                            .put("episodeLabel", count > 0 ? "全 " + count + " 集" : video.optString("rec_text", ""))
                            .put("category", "short")
                            .put("vid", video.optString("vid", ""))
                            .put("albumId", album > 0 ? String.valueOf(album) : "")
                            .put("seasonIndex", seasonIndex)
                            .put("season", seasonTag)
                            .put("tags", new JSONArray()));
                }
            }
        }
        boolean more = tab.optBoolean("has_more", false);
        /* rawTotal 是过滤前这一页实际收到多少条：标题不匹配、预约态都会被剔掉，
           items.length 可能远小于一页容量，调用方不能拿它判断有没有下一页。 */
        return new JSONObject().put("items", items).put("nextPage", more ? page + 1 : JSONObject.NULL)
                .put("rawCount", rawTotal);
    }

    // ---------------- 制作方资料（搜索结果系列归并的许可条件） ----------------

    /** 批量取制作方：一次 20 个 book_id，返回 id -> {name, mediaId, title, cover, episodeLabel}。 */
    static Map<String, JSONObject> credits(List<String> ids) throws Exception {
        Map<String, JSONObject> out = new LinkedHashMap<>();
        if (ids == null || ids.isEmpty()) return out;
        String[] who = identity();
        List<String> batch = new ArrayList<>();
        for (String id : ids) {
            if (id != null && id.matches("[0-9]{1,30}") && !out.containsKey(id) && !batch.contains(id)) batch.add(id);
            if (batch.size() >= 20) {
                fetchCredits(batch, who, out);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) fetchCredits(batch, who, out);
        return out;
    }

    private static void fetchCredits(List<String> batch, String[] who, Map<String, JSONObject> out) throws Exception {
        LinkedHashMap<String, String> values = new LinkedHashMap<>(HongguoV5.DEVICE);
        values.put("iid", who[1]);
        values.put("device_id", who[0]);
        values.put("book_id", join(batch, ","));
        values.put("book_type", "2");
        long now = System.currentTimeMillis();
        JSONObject root = parse(execute(HongguoV5.sign(DETAIL, values, null, now), null), "制作方资料");
        JSONArray rows = root.optJSONArray("data");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String id = row.optString("book_id", "");
            if (!id.matches("[0-9]{1,30}")) continue;
            int count = row.optInt("total_chapter_num",
                    row.optInt("chapter_number", row.optInt("final_chapter_number", 0)));
            out.put(id, new JSONObject()
                    .put("name", row.optString("author", "").trim())
                    .put("mediaId", row.optString("media_id", ""))
                    .put("title", row.optString("book_name", ""))
                    .put("cover", coverOf(row))
                    .put("episodeLabel", count > 0 ? "全 " + count + " 集" : ""));
        }
    }

    // ---------------- 工具 ----------------

    private static LinkedHashMap<String, String> versioned(String code, String name) {
        LinkedHashMap<String, String> values = new LinkedHashMap<>(HongguoV5.DEVICE);
        for (String key : VERSION_KEYS) values.put(key, code);
        values.put("version_name", name);
        return values;
    }

    private static String execute(HongguoV5.Signed signed, byte[] body) throws IOException {
        Request.Builder builder = new Request.Builder().url(signed.url);
        for (Map.Entry<String, String> entry : signed.headers.entrySet()) {
            builder.header(entry.getKey(), entry.getValue());
        }
        if (body != null) builder.post(RequestBody.create(JSON, body));
        return execute(builder.build());
    }

    private static String execute(Request request) throws IOException {
        try (Response response = HTTP.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("接口返回 HTTP " + response.code());
            if (response.body() == null) throw new IOException("接口没有返回内容");
            String text = response.body().string();
            if (text.isEmpty()) throw new IOException("接口返回空正文（身份或签名被拒）");
            return text;
        }
    }

    private static JSONObject parse(String text, String what) throws IOException {
        String clean = text.startsWith("\uFEFF") ? text.substring(1) : text;
        try {
            return new JSONObject(clean);
        } catch (Exception error) {
            throw new IOException(what + "返回了无法识别的内容");
        }
    }

    private static String first(JSONObject object, String... names) {
        for (String name : names) {
            String value = object.optString(name, "");
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    /**
     * 封面字段各家接口叫法不一样：红果搜索/联想是 series_cover，多详情是 thumb_url，
     * App 接口是 cover，官网 HTML 走 profile 里的 cover。
     */
    static String coverOf(JSONObject object) {
        if (object == null) return "";
        String[] names = {"cover", "series_cover", "cover_url", "series_cover_url",
                "thumb_url", "horizontal_cover", "poster", "image", "cover_uri", "thumb_uri"};
        List<String> found = new ArrayList<>();
        for (String name : names) {
            String value = rawUrl(object.opt(name));
            if (!value.isEmpty()) found.add(value);
        }
        /* 有的接口把封面做成 {url_list:[...]} / ["..."]，再往里兜一层 */
        for (String name : names) {
            Object raw = object.opt(name);
            if (raw instanceof JSONObject) {
                String value = rawUrl(((JSONObject) raw).opt("url_list"));
                if (value.isEmpty()) value = rawUrl(((JSONObject) raw).opt("uri"));
                if (!value.isEmpty()) found.add(value);
            } else if (raw instanceof JSONArray) {
                String value = rawUrl(((JSONArray) raw).opt(0));
                if (!value.isEmpty()) found.add(value);
            }
        }
        for (String value : found) {
            String cover = normalizeCover(value);
            /* 一张都转不成 JPEG 的 HEIC 别拿去当封面：WebView 解不了，只会留个灰块。 */
            if (!cover.isEmpty() && !cover.contains(".heic")) return cover;
        }
        return "";
    }

    /**
     * 把 HEIC 原图地址换成网站列表在用的 JPEG 模板。
     * 带时效签名的 HEIC 既解不了码、签名过期还会 403；换域名 + 换模板即可拿到 JPEG。
     */
    static String normalizeCover(String url) {
        if (url == null || url.isEmpty()) return "";
        java.util.regex.Matcher sign = java.util.regex.Pattern
                .compile("^https://(p\\d+)-reading-sign\\.fqnovelpic\\.com(/.*)$")
                .matcher(url);
        if (!sign.matches()) return url;
        String path = sign.group(2);
        int cut = path.indexOf('?');
        if (cut >= 0) path = path.substring(0, cut);
        path = path.replaceAll("~tplv-[^/]*$", "~tplv-shrink:640:0.image");
        return "https://" + sign.group(1) + "-novel.byteimg.com" + path;
    }

    /** 字段可能是字符串，也可能是 {uri/url/url_list} 或数组，统一取一个能用的 https 地址。 */
    private static String rawUrl(Object raw) {
        if (raw == null) return "";
        if (raw instanceof String) return cleanUrl((String) raw);
        if (raw instanceof JSONObject) {
            JSONObject object = (JSONObject) raw;
            String value = cleanUrl(object.optString("url", ""));
            if (value.isEmpty()) value = cleanUrl(object.optString("src", ""));
            if (value.isEmpty()) value = rawUrl(object.opt("url_list"));
            if (value.isEmpty()) {
                String uri = cleanUrl(object.optString("uri", ""));
                if (!uri.isEmpty()) value = uri;
            }
            return value;
        }
        if (raw instanceof JSONArray) {
            JSONArray array = (JSONArray) raw;
            for (int i = 0; i < array.length(); i++) {
                String value = rawUrl(array.opt(i));
                if (!value.isEmpty()) return value;
            }
        }
        return "";
    }

    private static String cleanUrl(String url) {
        if (url == null) return "";
        String value = url.trim();
        if (value.startsWith("//")) value = "https:" + value;
        if (value.startsWith("http://")) value = "https://" + value.substring(7);
        return value.startsWith("https://") ? value : "";
    }

    private static String normalize(String text) {
        return text == null ? "" : text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private static boolean isPinyin(String query) {
        if (query.isEmpty()) return false;
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) return false;
        }
        return true;
    }

    private static String join(List<String> values, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String value : values) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(value);
        }
        return sb.toString();
    }
}

package local.bilicomments;

import android.app.Activity;
import android.os.SystemClock;
import android.util.Log;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CommentOrdering {
    private static final String PREFIX = "com.bapis.bilibili.main.community.reply.v1.";
    private static final String PAGINATION = "com.bapis.bilibili.pagination.FeedPagination";
    private static final String KMP_CALLBACK = "whz0";
    private static final String JAVA_CALLBACK = "com.bilibili.lib.moss.api.MossResponseHandler";
    private static final String TAG = "BiliLocalComments";
    private static final String[] LABELS = {"按时间", "按回复数", "按点赞数"};
    private static final String[] TITLES = {"最新评论", "回复最多", "点赞最多"};
    private static final ExecutorService REQUESTS = Executors.newFixedThreadPool(2);
    private static final int TIME = 0;
    private static final int REPLIES = 1;
    private static final long CACHE_AGE_MS = 120_000L;
    private static final int CACHE_ROW_LIMIT = 5_000;
    private static final long PAGE_START_INTERVAL_MS = 240L;
    private static final Map<Long, Scan> CACHE = new LinkedHashMap<>(4, 0.75f, true);
    private static final Map<Activity, VideoSelection> JAVA_PAGES = new WeakHashMap<>();
    private static final Map<Activity, VideoSelection> KMP_PAGES = new WeakHashMap<>();
    private static final Object PAGE_REQUEST = new Object();
    private static long nextPageAt;
    private static volatile VideoSelection javaVideo;
    private static volatile VideoSelection kmpVideo;

    private CommentOrdering() {}

    public static boolean interceptJava(Object request, Object handler) {
        if (request == null) return false;
        String name = request.getClass().getName();
        if (name.equals(PREFIX + "DetailListReq")) return interceptDetail(request, handler, false);
        if (!name.equals(PREFIX + "MainListReq")) return false;
        return intercept(request, handler, false);
    }

    public static boolean interceptKmp(Object request, Object handler) {
        if (request == null || !request.getClass().getName().equals(PREFIX + "KMainListReq")) return false;
        return intercept(request, handler, true);
    }

    public static boolean interceptKmpDetail(Object request, Object handler) {
        if (request == null || !request.getClass().getName().equals(PREFIX + "o")) return false;
        return interceptDetail(request, handler, true);
    }

    private static boolean interceptDetail(Object request, Object handler, boolean kmp) {
        if (handler == null) return false;
        try {
            if (number(call(request, "getType")) != 1 || number(call(request, "getRoot")) <= 0) return false;
            Class<?> callback = load(kmp ? KMP_CALLBACK : JAVA_CALLBACK);
            if (!callback.isInstance(handler)) return false;
            REQUESTS.execute(() -> runDetail(request, handler, callback, kmp));
            return true;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            logFailure("Cannot handle opened comment thread", failure);
            return false;
        }
    }

    private static void runDetail(Object original, Object handler, Class<?> callback, boolean kmp) {
        try {
            Object request = kmp ? toJavaRequest(original, "DetailListReq") : original;
            Object moss = load(PREFIX + "ReplyMoss").getConstructor().newInstance();
            Object reply = call(moss, "executeDetailList", request);
            Object expanded = reply;
            try {
                expanded = FoldedComments.detailPage(moss, request, reply);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                logFailure("Original folded thread kept", failure);
            }
            respond(handler, callback, kmp ? toKmpReply(expanded, "KDetailListReply") : expanded);
        } catch (Exception failure) {
            logFailure("Thread load failed", failure);
            notifyError(handler, callback, kmp, failure);
        }
    }

    public static void cycleV3(Object reducer) {
        try {
            Object state = read(reducer, "$state");
            Object subject = read(state, "a");
            Object action = read(reducer, "$action");
            if (number(read(subject, "b")) == 1L && number(read(action, "a")) == 0L) {
                long id = number(read(subject, "a"));
                VideoSelection page = visiblePage(false);
                if (page != null && page.id == id) cycle(page);
            }
        } catch (ReflectiveOperationException ignored) {
            // This hook only handles the main video comment list.
        }
    }

    public static void cycleKmp(Object pageInfo) {
        try {
            Object pageType = read(pageInfo, "c");
            if (pageType instanceof Enum && ((Enum<?>) pageType).name().equals("LIST")) {
                VideoSelection page = visiblePage(true);
                if (page != null) cycle(page);
            }
        } catch (ReflectiveOperationException ignored) {
            // Detail pages and alternate actions use the original ordering.
        }
    }

    private static synchronized void cycle(VideoSelection video) {
        if (video.kmp) kmpVideo = video;
        else javaVideo = video;
        video.mode = (video.mode + 1) % LABELS.length;
        Log.d(TAG, "Selected order=" + video.mode);
    }

    private static synchronized VideoSelection selectVideo(long id, boolean kmp, Activity activity) {
        Map<Activity, VideoSelection> pages = kmp ? KMP_PAGES : JAVA_PAGES;
        VideoSelection latest = kmp ? kmpVideo : javaVideo;
        VideoSelection current = activity == null ? latest : pages.get(activity);
        if (current == null && latest != null && latest.id == id && latest.activity.get() == null) {
            current = latest;
        }
        if (current == null || current.id != id) current = new VideoSelection(id, kmp, activity);
        if (activity != null) {
            if (current.activity.get() == null) current.activity = new WeakReference<>(activity);
            pages.put(activity, current);
        }
        if (kmp) kmpVideo = current;
        else javaVideo = current;
        return current;
    }

    private static synchronized VideoSelection visiblePage(boolean kmp) {
        Activity activity = CommentLoading.topActivity();
        VideoSelection latest = kmp ? kmpVideo : javaVideo;
        if (activity == null) return latest;
        VideoSelection page = (kmp ? KMP_PAGES : JAVA_PAGES).get(activity);
        if (page != null) return page;
        return latest != null && latest.activity.get() == null ? latest : null;
    }

    private static boolean active(VideoSelection video) {
        return (video.kmp ? kmpVideo : javaVideo) == video;
    }

    private static synchronized Scan cached(long id, String category) {
        Scan scan = CACHE.get(id);
        if (scan == null || !scan.category.equals(category)) return null;
        if (SystemClock.elapsedRealtime() - scan.timestamp <= CACHE_AGE_MS) return scan;
        CACHE.remove(id);
        return null;
    }

    private static synchronized void cache(Scan scan) {
        CACHE.put(scan.id, scan);
        int rows = CACHE.values().stream().mapToInt(item -> item.rows.size()).sum();
        var oldest = CACHE.values().iterator();
        while (CACHE.size() > 1 && (CACHE.size() > 3 || rows > CACHE_ROW_LIMIT)) {
            rows -= oldest.next().rows.size();
            oldest.remove();
        }
    }

    private static boolean intercept(Object original, Object handler, boolean kmp) {
        if (handler == null) return false;
        try {
            long kind = number(call(original, "getType"));
            long id = number(call(original, "getOid"));
            if (kind != 1 || id <= 0) return false;
            boolean anchored = number(call(original, "getRpid")) != 0 || number(call(original, "getSeekRpid")) != 0;
            String category = string(call(original, "getFilterTagName"));
            if (anchored || (!kmp && !category.isEmpty())) return false;
            Class<?> callback = load(kmp ? KMP_CALLBACK : JAVA_CALLBACK);
            if (!callback.isInstance(handler)) {
                Log.w(TAG, "Comment callback type mismatch kmp=" + kmp);
                return false;
            }
            VideoSelection video = selectVideo(id, kmp, CommentLoading.topActivity());
            int selected = video.mode;
            Log.d(TAG, "Handling request kmp=" + kmp + " order=" + selected);
            REQUESTS.execute(() -> run(original, handler, callback, video, selected, category));
            return true;
        } catch (ReflectiveOperationException | RuntimeException incompatible) {
            logFailure("Cannot handle main comment request", incompatible);
            return false;
        }
    }

    private static boolean timeMode(Object request, boolean kmp) throws ReflectiveOperationException {
        if (!kmp) return number(call(request, "getModeValue")) == 2;
        Object value = call(request, "getMode");
        return value != null && number(call(value, "getValue")) == 2;
    }

    private static void run(Object original, Object handler, Class<?> callback, VideoSelection video,
                            int selected, String category) {
        boolean kmp = video.kmp;
        try {
            Object request = kmp ? toJavaRequest(original, "MainListReq") : original;
            if (number(call(request, "getOid")) != video.id || number(call(request, "getType")) != 1) {
                throw new IllegalStateException("Comment request changed during conversion");
            }
            Object moss = load(PREFIX + "ReplyMoss").getConstructor().newInstance();
            Object reply;
            if (selected == TIME) {
                Object timeRequest = timeMode(original, kmp) ? request : requestWithTimeMode(request, null);
                reply = fetch(moss, timeRequest);
                try {
                    reply = FoldedComments.mainPage(moss, timeRequest, reply);
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    logFailure("Original folded main page kept", failure);
                }
                reply = withSortHeader(reply, TIME);
            } else {
                Scan scan = loadScan(moss, request, video, category);
                if (!active(video) || video.mode != selected) throw new InterruptedException("排序已切换");
                reply = ranked(scan, selected);
                Log.d(TAG, "Ranked order=" + selected + " count=" + scan.rows.size());
            }
            respond(handler, callback, kmp ? toKmpReply(reply, "KMainListReply") : reply);
        } catch (Exception failure) {
            if (!(failure instanceof InterruptedException)) logFailure("Comment load failed", failure);
            notifyError(handler, callback, kmp, failure);
        }
    }

    private static void respond(Object handler, Class<?> callback, Object reply) throws ReflectiveOperationException {
        if (reply == null) throw new IllegalStateException("评论接口返回空结果");
        callback.getMethod("onNext", Object.class).invoke(handler, reply);
        callback.getMethod("onCompleted").invoke(handler);
    }

    private static Scan loadScan(Object moss, Object request, VideoSelection video, String category)
            throws Exception {
        synchronized (video.scanLock) {
            checkScanActive(video);
            Scan scan = cached(video.id, category);
            if (scan != null) return scan;
            CommentLoading progress = CommentLoading.start(video.activity.get(), () -> LABELS[video.mode],
                () -> active(video) && video.mode != TIME);
            boolean failed = true;
            try {
                scan = scanAll(moss, request, video, category, progress);
                if (scan.waiting.isEmpty()) cache(scan);
                failed = false;
                return scan;
            } finally {
                progress.finish(failed && active(video) && video.mode != TIME);
            }
        }
    }

    private static void checkScanActive(VideoSelection video) throws InterruptedException {
        if (!active(video) || video.mode == TIME) throw new InterruptedException("已离开当前排行");
    }

    private static Object fetchPage(Object moss, Object request, VideoSelection video) throws Exception {
        synchronized (PAGE_REQUEST) {
            checkScanActive(video);
            long remaining = nextPageAt - SystemClock.elapsedRealtime();
            if (remaining > 0) Thread.sleep(remaining);
            checkScanActive(video);
            nextPageAt = SystemClock.elapsedRealtime() + PAGE_START_INTERVAL_MS;
            return fetch(moss, request);
        }
    }

    private static Scan scanAll(Object moss, Object original, VideoSelection video, String category, CommentLoading progress)
            throws Exception {
        var collected = new LinkedHashMap<Long, Row>();
        var pinnedIds = new java.util.HashSet<Long>();
        var visitedOffsets = new HashSet<String>();
        var waiting = new LinkedHashMap<String, Object>();
        FoldedComments.Reader foldReader = new FoldedComments.Reader(moss, original, 0,
            () -> active(video) && video.mode != TIME);
        int foldedCount = 0;
        Object initial = null;
        RowFields fields = null;
        String offset = "";
        long started = SystemClock.elapsedRealtime();
        for (int page = 0; page < 1000; page++) {
            if (SystemClock.elapsedRealtime() - started > 480_000L) {
                throw new IllegalStateException("加载评论超时");
            }
            if (!visitedOffsets.add(offset)) throw new IllegalStateException("评论分页游标重复");
            Object latest = fetchPage(moss, requestWithTimeMode(original, offset), video);
            if (latest == null) throw new IllegalStateException("评论接口返回空结果");
            if (initial == null) {
                initial = latest;
                rememberPinned(initial, pinnedIds);
            }
            FoldedComments expanded = foldReader.expand(latest, call(latest, "getRepliesList"));
            foldedCount += expanded.expandedCount;
            for (Object card : expanded.waiting) {
                String key = string(call(call(call(card, "getFold"), "getFoldPagination"), "getOffset"));
                waiting.putIfAbsent(key, card);
            }
            for (Object reply : expanded.rows) {
                if (fields == null) fields = new RowFields(reply.getClass());
                Row row = fields.read(reply);
                if (row.id > 0 && !pinnedIds.contains(row.id)) collected.putIfAbsent(row.id, row);
            }
            progress.loaded(collected.size());
            Object cursor = call(latest, "getCursor");
            Object pagination = call(latest, "getPaginationReply");
            String next = string(call(pagination, "getNextOffset"));
            boolean cursorEnded = Boolean.TRUE.equals(call(cursor, "getIsEnd"));
            boolean nextEnded = next.isEmpty() || next.equals("no-next-offset");
            boolean ended = cursorEnded || nextEnded;
            if (ended) {
                Log.d(TAG, "Reached last page pages=" + (page + 1) + " count=" + collected.size()
                    + " folded=" + foldedCount + " waiting=" + waiting.size()
                    + " cursorEnd=" + cursorEnded + " noNext=" + nextEnded
                    + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
                return new Scan(video.id, category, SystemClock.elapsedRealtime(), initial,
                    new ArrayList<>(collected.values()), new ArrayList<>(waiting.values()));
            }
            offset = next;
            if (page == 0 || (page + 1) % 12 == 0) {
                Log.d(TAG, "Scanning pages=" + (page + 1) + " count=" + collected.size());
            }
        }
        throw new IllegalStateException("尚未到达评论末页");
    }

    private static final class VideoSelection {
        final long id;
        final boolean kmp;
        final Object scanLock = new Object();
        volatile WeakReference<Activity> activity;
        volatile int mode = REPLIES;

        VideoSelection(long id, boolean kmp, Activity activity) {
            this.id = id;
            this.kmp = kmp;
            this.activity = new WeakReference<>(activity);
        }
    }

    private static final class RowFields {
        final Method id;
        final Method replies;
        final Method likes;
        final Method time;

        RowFields(Class<?> type) throws NoSuchMethodException {
            id = type.getMethod("getId");
            replies = type.getMethod("getCount");
            likes = type.getMethod("getLike");
            time = type.getMethod("getCtime");
        }

        Row read(Object reply) throws ReflectiveOperationException {
            return new Row(reply, number(id.invoke(reply)), number(replies.invoke(reply)),
                number(likes.invoke(reply)), number(time.invoke(reply)));
        }
    }

    private static void rememberPinned(Object reply, java.util.Set<Long> ids) throws ReflectiveOperationException {
        for (Object item : (List<?>) call(reply, "getTopRepliesList")) {
            ids.add(number(call(item, "getId")));
        }
        for (String name : new String[]{"UpTop", "AdminTop", "VoteTop"}) {
            if (Boolean.TRUE.equals(call(reply, "has" + name))) {
                ids.add(number(call(call(reply, "get" + name), "getId")));
            }
        }
    }

    private static Object ranked(Scan scan, int chosen) throws ReflectiveOperationException {
        List<Row> ordered = new ArrayList<>(scan.rows);
        Comparator<Row> byReplies = Comparator.comparingLong((Row row) -> row.replies).reversed();
        Comparator<Row> byLikes = Comparator.comparingLong((Row row) -> row.likes).reversed();
        Comparator<Row> ranking = chosen == 1 ? byReplies.thenComparing(byLikes) : byLikes.thenComparing(byReplies);
        ordered.sort(ranking.thenComparing(Comparator.comparingLong((Row r) -> r.time).reversed())
            .thenComparingLong(r -> r.id));
        List<Object> protobufRows = new ArrayList<>(ordered.size());
        for (Row row : ordered) protobufRows.add(row.protobuf);
        Object builder = staticCall(scan.first.getClass(), "newBuilder", scan.first);
        FoldedComments.replaceRows(builder, protobufRows);
        var retryCards = new ArrayList<Object>();
        for (Object card : scan.waiting) retryCards.add(FoldedComments.atRank(card, ordered.size()));
        FoldedComments.replaceCards(builder, retryCards);
        applySortHeader(builder, scan.first, chosen);
        Object cursor = call(scan.first, "getCursor");
        Object cursorBuilder = staticCall(cursor.getClass(), "newBuilder", cursor);
        call(cursorBuilder, "setIsEnd", true);
        call(cursorBuilder, "setModeText", LABELS[chosen]);
        call(builder, "setCursor", call(cursorBuilder, "build"));
        Object paging = call(scan.first, "getPaginationReply");
        Object pagingBuilder = staticCall(paging.getClass(), "newBuilder", paging);
        call(pagingBuilder, "setPrevOffset", "");
        call(pagingBuilder, "setNextOffset", "");
        call(builder, "setPaginationReply", call(pagingBuilder, "build"));
        return call(builder, "build");
    }

    private static Object withSortHeader(Object reply, int chosen) throws ReflectiveOperationException {
        if (reply == null) return null;
        Object builder = staticCall(reply.getClass(), "newBuilder", reply);
        applySortHeader(builder, reply, chosen);
        return call(builder, "build");
    }

    private static void applySortHeader(Object builder, Object reply, int chosen) throws ReflectiveOperationException {
        call(builder, "setModeText", LABELS[chosen]);
        Object controls = call(reply, "getSubjectControl");
        Object updated = staticCall(controls.getClass(), "newBuilder", controls);
        call(updated, "setTitle", TITLES[chosen]);
        if (number(call(controls, "getSwitcherType")) == 2) call(updated, "setSwitcherType", 1L);
        call(builder, "setSubjectControl", call(updated, "build"));
    }

    private static Object requestWithTimeMode(Object original, String offset) throws ReflectiveOperationException {
        Object builder = staticCall(original.getClass(), "newBuilder", original);
        call(builder, "setModeValue", 2);
        if (offset != null) {
            Object pagination = staticCall(load(PAGINATION), "newBuilder");
            call(pagination, "setOffset", offset);
            call(builder, "setPagination", call(pagination, "build"));
            call(builder, "clearCursor");
            call(builder, "clearClientRecallRpids");
        }
        return call(builder, "build");
    }

    private static Object fetch(Object moss, Object request) throws ReflectiveOperationException {
        return call(moss, "executeMainList", request);
    }

    private static Object toJavaRequest(Object kmp, String javaType) throws ReflectiveOperationException {
        Object protobuf = load("kotlinx.serialization.protobuf.ProtoBuf").getField("Default").get(null);
        Object companion = kmp.getClass().getField("Companion").get(null);
        byte[] payload = (byte[]) call(protobuf, "encodeToByteArray", call(companion, "serializer"), kmp);
        return staticCall(load(PREFIX + javaType), "parseFrom", payload);
    }

    private static Object toKmpReply(Object reply, String kmpType) throws ReflectiveOperationException {
        if (reply == null) return null;
        Object protobuf = load("kotlinx.serialization.protobuf.ProtoBuf").getField("Default").get(null);
        Object companion = load(PREFIX + kmpType).getField("Companion").get(null);
        return call(protobuf, "decodeFromByteArray", call(companion, "serializer"), call(reply, "toByteArray"));
    }

    private static void notifyError(Object handler, Class<?> callback, boolean kmp, Exception failure) {
        try {
            Class<?> base = load(kmp ? "kntr.base.moss.api.KMossException" : "com.bilibili.lib.moss.api.MossException");
            Throwable cause = failure instanceof InvocationTargetException
                ? ((InvocationTargetException) failure).getTargetException() : failure;
            Object error = base.isInstance(cause) ? cause : makeError(base, cause);
            callback.getMethod("onError", base).invoke(handler, error);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            try { callback.getMethod("onCompleted").invoke(handler); }
            catch (ReflectiveOperationException ignoredAgain) {}
        }
    }

    private static Object makeError(Class<?> base, Throwable cause) throws ReflectiveOperationException {
        try {
            return base.getConstructor(String.class, Throwable.class).newInstance("评论加载未完成", cause);
        } catch (NoSuchMethodException | InstantiationException ignored) {}
        for (Class<?> candidate : base.getDeclaredClasses()) {
            if (!base.isAssignableFrom(candidate)) continue;
            try {
                return candidate.getConstructor(Throwable.class).newInstance(cause);
            } catch (NoSuchMethodException ignored) {}
            try {
                return candidate.getConstructor(String.class).newInstance("评论加载未完成");
            } catch (NoSuchMethodException ignored) {}
        }
        throw new NoSuchMethodException(base.getName());
    }

    static void logFailure(String activity, Exception failure) {
        Throwable cause = failure instanceof InvocationTargetException
            ? ((InvocationTargetException) failure).getTargetException() : failure;
        String member = cause instanceof NoSuchMethodException || cause instanceof NoSuchFieldException
            ? " " + cause.getMessage() : "";
        Log.w(TAG, activity + ": " + cause.getClass().getSimpleName() + member);
    }

    private static Object read(Object target, String name) throws ReflectiveOperationException {
        if (target == null) throw new NoSuchFieldException(name);
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    static Class<?> load(String name) throws ClassNotFoundException {
        return Class.forName(name, false, CommentOrdering.class.getClassLoader());
    }

    static Object staticCall(Class<?> cls, String name, Object... args) throws ReflectiveOperationException {
        return invoke(cls, null, name, args);
    }

    static Object call(Object receiver, String name, Object... args) throws ReflectiveOperationException {
        return invoke(receiver.getClass(), receiver, name, args);
    }

    private static Object invoke(Class<?> cls, Object receiver, String name, Object[] args)
            throws ReflectiveOperationException {
        for (Method method : cls.getMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != args.length ||
                (receiver == null) != Modifier.isStatic(method.getModifiers())) continue;
            Class<?>[] types = method.getParameterTypes();
            boolean matches = true;
            for (int index = 0; index < args.length; index++) {
                Class<?> type = types[index];
                Object arg = args[index];
                if (!type.isInstance(arg) && !(arg instanceof Integer && type == int.class) &&
                    !(arg instanceof Long && type == long.class) &&
                    !(arg instanceof Boolean && type == boolean.class)) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                if (!Modifier.isPublic(method.getDeclaringClass().getModifiers())) method.setAccessible(true);
                return method.invoke(receiver, args);
            }
        }
        throw new NoSuchMethodException(cls.getName() + "." + name);
    }

    static String string(Object value) {
        return value instanceof String ? (String) value : "";
    }

    static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private static final class Row {
        final Object protobuf;
        final long id;
        final long replies;
        final long likes;
        final long time;

        Row(Object protobuf, long id, long replies, long likes, long time) {
            this.protobuf = protobuf;
            this.id = id;
            this.replies = replies;
            this.likes = likes;
            this.time = time;
        }
    }

    private static final class Scan {
        final long id;
        final String category;
        final long timestamp;
        final Object first;
        final List<Row> rows;
        final List<Object> waiting;

        Scan(long id, String category, long timestamp, Object first, List<Row> rows, List<Object> waiting) {
            this.id = id;
            this.category = category;
            this.timestamp = timestamp;
            this.first = first;
            this.rows = rows;
            this.waiting = waiting;
        }
    }
}

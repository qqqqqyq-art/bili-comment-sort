package local.bilicomments;

import android.util.Log;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

import static local.bilicomments.CommentOrdering.call;
import static local.bilicomments.CommentOrdering.load;
import static local.bilicomments.CommentOrdering.number;
import static local.bilicomments.CommentOrdering.staticCall;
import static local.bilicomments.CommentOrdering.string;

final class FoldedComments {
    private static final String TAG = "BiliLocalComments";
    private static final String FOLD_REQUEST = "com.bapis.bilibili.main.community.reply.v1.FoldListReq";
    private static final String PAGINATION = "com.bapis.bilibili.pagination.FeedPagination";
    private static final int PAGE_LIMIT = 1000;

    final List<?> rows;
    final List<Object> cards;
    final List<Object> waiting;
    final int expandedCount;
    final boolean changed;

    private FoldedComments(List<?> rows, List<Object> cards, List<Object> waiting, int expandedCount, boolean changed) {
        this.rows = rows;
        this.cards = cards;
        this.waiting = waiting;
        this.expandedCount = expandedCount;
        this.changed = changed;
    }

    static Object mainPage(Object moss, Object request, Object reply) throws Exception {
        if (reply == null) return null;
        FoldedComments result = new Reader(moss, request, 0, () -> true).expand(reply, call(reply, "getRepliesList"));
        if (!result.changed) return reply;
        Object output = builder(reply);
        replaceRows(output, result.rows);
        replaceCards(output, result.cards);
        return call(output, "build");
    }

    static Object detailPage(Object moss, Object request, Object reply) throws Exception {
        if (reply == null || !Boolean.TRUE.equals(call(reply, "hasRoot"))) return reply;
        long rootId = number(call(request, "getRoot"));
        Object root = call(reply, "getRoot");
        if (rootId <= 0 || number(call(root, "getId")) != rootId) return reply;

        String initialOffset = string(call(call(request, "getPagination"), "getOffset"));
        Object initialCursor = call(request, "getCursor");
        if (!initialOffset.isEmpty() || number(call(initialCursor, "getNext")) != 0
            || number(call(initialCursor, "getPrev")) != 0) return reply;

        var reader = new Reader(moss, request, rootId, () -> true);
        var ordinary = new ArrayList<Object>();
        var rows = new LinkedHashMap<Long, TimedReply>();
        var decorations = new ArrayList<CardPosition>();
        var offsets = new HashSet<String>();
        Object page = reply;
        int scanned = 0;
        boolean changed = false;
        while (true) {
            Object pageRoot = call(page, "getRoot");
            if (number(call(pageRoot, "getId")) != rootId) return reply;
            List<?> originals = (List<?>) call(pageRoot, "getRepliesList");
            ordinary.addAll(originals);
            FoldedComments expanded = reader.expand(page, originals);
            changed |= expanded.changed;
            collectThreadPage(expanded, rows, decorations);
            scanned++;
            String next = string(call(call(page, "getPaginationReply"), "getNextOffset"));
            if (next.equals("no-next-offset")) break;
            long cursorNext = next.isEmpty() ? nextThreadCursor(page) : 0;
            if (next.isEmpty() && cursorNext == 0) break;
            String pageKey = next.isEmpty() ? "cursor:" + cursorNext : "offset:" + next;
            if (scanned >= PAGE_LIMIT || !offsets.add(pageKey)) return reply;
            Thread.sleep(240L);
            page = fetchThreadPage(moss, request, next, cursorNext);
            if (page == null || !Boolean.TRUE.equals(call(page, "hasRoot"))) return reply;
        }

        if (scanned == 1 && !changed) return reply;
        var ranked = new ArrayList<>(rows.values());
        boolean containsFolded = !reader.shownFolded.isEmpty();
        if (containsFolded && ranked.stream().anyMatch(row -> row.time <= 0)) return reply;
        var preMergePositions = new HashMap<Long, Integer>();
        for (int index = 0; index < ranked.size(); index++) preMergePositions.put(ranked.get(index).id, index);
        boolean ascending = existingTimeRunsAscending(ordinary);
        if (containsFolded) sortThreadByTime(ranked, ascending);

        var sortedRows = new ArrayList<Object>(ranked.size());
        var positions = new HashMap<Long, Integer>();
        int moved = 0;
        for (int index = 0; index < ranked.size(); index++) {
            TimedReply row = ranked.get(index);
            if (reader.shownFolded.contains(row.id) && preMergePositions.get(row.id) != index) moved++;
            sortedRows.add(row.reply);
            positions.put(row.id, index);
        }
        var rebasedCards = new ArrayList<Object>();
        for (CardPosition card : decorations) {
            Integer target = positions.get(card.nearbyId);
            long rank = target == null ? sortedRows.size() : target + (card.after ? 1L : 0L);
            rebasedCards.add(atRank(card.card, rank));
        }
        Object rootBuilder = builder(root);
        replaceRows(rootBuilder, sortedRows);
        Object output = builder(reply);
        call(output, "setRoot", call(rootBuilder, "build"));
        replaceCards(output, rebasedCards);
        if (scanned > 1) finishThreadPagination(reply, output);
        Object result = call(output, "build");
        Log.d(TAG, "Thread time order ready direction=" + (ascending ? "asc" : "desc")
            + " pages=" + scanned + " count=" + sortedRows.size() + " folded=" + reader.shownFolded.size()
            + " repositioned=" + moved);
        return result;
    }

    private static long nextThreadCursor(Object page) throws ReflectiveOperationException {
        Object cursor = call(page, "getCursor");
        return Boolean.TRUE.equals(call(cursor, "getIsEnd")) ? 0 : number(call(cursor, "getNext"));
    }

    private static void collectThreadPage(FoldedComments expanded, Map<Long, TimedReply> rows,
                                          List<CardPosition> decorations) throws ReflectiveOperationException {
        for (Object reply : expanded.rows) {
            var row = new TimedReply(reply);
            rows.putIfAbsent(row.id, row);
        }
        for (Object card : expanded.cards) {
            long rank = Math.max(0, number(call(card, "getDisplayRank")));
            int length = expanded.rows.size();
            boolean after = rank >= length;
            long nearby = length == 0 ? 0 : number(call(expanded.rows.get((int) Math.min(rank, length - 1)), "getId"));
            decorations.add(new CardPosition(card, nearby, after));
        }
    }

    private static Object fetchThreadPage(Object moss, Object original, String offset, long cursorNext)
            throws ReflectiveOperationException {
        Object request = builder(original);
        if (offset.isEmpty()) {
            Object cursor = builder(call(original, "getCursor"));
            call(cursor, "clearPrev");
            call(cursor, "setNext", cursorNext);
            call(request, "clearPagination");
            call(request, "setCursor", call(cursor, "build"));
        } else {
            Object paging = builder(call(original, "getPagination"));
            call(paging, "setOffset", offset);
            call(request, "clearCursor");
            call(request, "setPagination", call(paging, "build"));
        }
        return call(moss, "executeDetailList", call(request, "build"));
    }

    private static void finishThreadPagination(Object reply, Object output) throws ReflectiveOperationException {
        Object cursor = builder(call(reply, "getCursor"));
        call(cursor, "setIsEnd", true);
        call(output, "setCursor", call(cursor, "build"));
        Object paging = builder(call(reply, "getPaginationReply"));
        call(paging, "setPrevOffset", "");
        call(paging, "setNextOffset", "");
        call(output, "setPaginationReply", call(paging, "build"));
    }

    private static boolean existingTimeRunsAscending(List<?> replies) throws ReflectiveOperationException {
        long previous = 0;
        int steps = 0;
        for (Object reply : replies) {
            long time = number(call(reply, "getCtime"));
            if (time <= 0) continue;
            if (previous > 0) steps += Long.compare(time, previous);
            previous = time;
        }
        return steps >= 0;
    }

    private static void sortThreadByTime(List<TimedReply> rows, boolean ascending) {
        Comparator<TimedReply> time = Comparator.comparingLong(row -> row.time);
        rows.sort(ascending ? time : time.reversed());
    }

    private static final class TimedReply {
        final Object reply;
        final long id;
        final long time;

        TimedReply(Object reply) throws ReflectiveOperationException {
            this.reply = reply;
            this.id = number(call(reply, "getId"));
            this.time = number(call(reply, "getCtime"));
        }
    }

    private static final class CardPosition {
        final Object card;
        final long nearbyId;
        final boolean after;

        CardPosition(Object card, long nearbyId, boolean after) {
            this.card = card;
            this.nearbyId = nearbyId;
            this.after = after;
        }
    }

    static void replaceRows(Object builder, List<?> rows) throws ReflectiveOperationException {
        call(builder, "clearReplies");
        call(builder, "addAllReplies", rows);
    }

    static void replaceCards(Object builder, List<?> cards) throws ReflectiveOperationException {
        call(builder, "clearMixedCards");
        if (!cards.isEmpty()) call(builder, "addAllMixedCards", cards);
    }

    static Object atRank(Object card, long rank) throws ReflectiveOperationException {
        if (number(call(card, "getDisplayRank")) == rank) return card;
        Object updated = builder(card);
        call(updated, "setDisplayRank", rank);
        return call(updated, "build");
    }

    private static Object builder(Object message) throws ReflectiveOperationException {
        return staticCall(message.getClass(), "newBuilder", message);
    }

    static final class Reader {
        private final Object moss;
        private final long oid;
        private final long kind;
        private final long root;
        private final String extra;
        private final BooleanSupplier active;
        private final Map<String, List<Object>> groups = new HashMap<>();
        private final Set<Long> shownFolded = new HashSet<>();
        private final Set<String> failedGroups = new HashSet<>();

        Reader(Object moss, Object request, long root, BooleanSupplier active) throws ReflectiveOperationException {
            this.moss = moss;
            this.oid = number(call(request, "getOid"));
            this.kind = number(call(request, "getType"));
            this.root = root;
            this.extra = string(call(request, "getExtra"));
            this.active = active;
        }

        FoldedComments expand(Object page, Object comments) throws Exception {
            List<?> ordinary = (List<?>) comments;
            var remaining = new ArrayList<Object>();
            var waiting = new ArrayList<Object>();
            var insertions = new TreeMap<Integer, List<Object>>();
            Set<Long> seen = null;
            int inserted = 0;
            boolean removedCard = false;

            for (Object card : (List<?>) call(page, "getMixedCardsList")) {
                if (!Boolean.TRUE.equals(call(card, "hasFold"))) {
                    remaining.add(card);
                    continue;
                }
                Object fold = call(card, "getFold");
                String start = string(call(call(fold, "getFoldPagination"), "getOffset"));
                List<Object> result = group(start);
                if (result == null || result.isEmpty()) {
                    remaining.add(card);
                    waiting.add(card);
                    continue;
                }
                if (seen == null) {
                    seen = new HashSet<>();
                    for (Object row : ordinary) seen.add(number(call(row, "getId")));
                }
                int position = (int) Math.max(0, Math.min(ordinary.size(), number(call(card, "getDisplayRank"))));
                List<Object> here = insertions.computeIfAbsent(position, ignored -> new ArrayList<>());
                for (Object row : result) {
                    long id = number(call(row, "getId"));
                    if (id > 0 && seen.add(id) && shownFolded.add(id)) {
                        here.add(row);
                        inserted++;
                    }
                }
                removedCard = true;
            }

            if (inserted == 0) return new FoldedComments(ordinary, remaining, waiting, 0, removedCard);
            var rows = new ArrayList<Object>(ordinary.size() + inserted);
            int consumed = 0;
            for (var entry : insertions.entrySet()) {
                int position = entry.getKey();
                rows.addAll(ordinary.subList(consumed, position));
                rows.addAll(entry.getValue());
                consumed = position;
            }
            rows.addAll(ordinary.subList(consumed, ordinary.size()));
            for (int index = 0; index < remaining.size(); index++) {
                Object card = remaining.get(index);
                long oldRank = number(call(card, "getDisplayRank"));
                long position = Math.max(0, Math.min(ordinary.size(), oldRank));
                if (oldRank < 0) continue;
                for (var entry : insertions.entrySet()) {
                    if (entry.getKey() > oldRank) break;
                    position += entry.getValue().size();
                }
                remaining.set(index, atRank(card, position));
            }
            return new FoldedComments(rows, remaining, waiting, inserted, true);
        }

        private List<Object> group(String start) throws InterruptedException {
            if (groups.containsKey(start)) return groups.get(start);
            if (failedGroups.contains(start)) return null;
            try {
                List<Object> rows = readGroup(start);
                groups.put(start, rows);
                Log.d(TAG, "Fold group read scope=" + (root == 0 ? "main" : "thread") + " count=" + rows.size());
                return rows;
            } catch (InterruptedException canceled) {
                throw canceled;
            } catch (Exception failed) {
                failedGroups.add(start);
                CommentOrdering.logFailure("Fold group left available in stock UI", failed);
                return null;
            }
        }

        private List<Object> readGroup(String start) throws Exception {
            var seenOffsets = new HashSet<String>();
            var rows = new ArrayList<Object>();
            String offset = start;
            for (int page = 0; page < PAGE_LIMIT; page++) {
                if (!active.getAsBoolean()) throw new InterruptedException("已离开评论区");
                if (!seenOffsets.add(offset)) throw new IllegalStateException("折叠评论游标重复");
                Object paging = staticCall(load(PAGINATION), "newBuilder");
                call(paging, "setOffset", offset);
                Object request = staticCall(load(FOLD_REQUEST), "newBuilder");
                call(request, "setOid", oid);
                call(request, "setType", kind);
                call(request, "setExtra", extra);
                call(request, "setPagination", call(paging, "build"));
                Object reply = call(moss, "executeFoldList", call(request, "build"));
                if (reply == null) throw new IllegalStateException("折叠评论返回空结果");
                for (Object row : (List<?>) call(reply, "getRepliesList")) {
                    long rowRoot = number(call(row, "getRoot"));
                    long rowOid = number(call(row, "getOid"));
                    if ((rowRoot != 0 && rowRoot != root) || (rowOid != 0 && rowOid != oid)) {
                        throw new IllegalStateException("折叠评论所属列表不匹配");
                    }
                    rows.add(row);
                }
                offset = string(call(call(reply, "getPaginationReply"), "getNextOffset"));
                if (offset.isEmpty() || offset.equals("no-next-offset")) return rows;
                Thread.sleep(120L);
            }
            throw new IllegalStateException("尚未读到折叠评论末页");
        }
    }
}

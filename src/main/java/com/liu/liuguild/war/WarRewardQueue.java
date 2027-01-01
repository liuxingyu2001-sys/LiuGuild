package com.liu.liuguild.war;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 只登记本进程已认领但尚未开始发放的行，停服与第一笔外部操作互斥。 */
final class WarRewardQueue<T> {
    private final Set<T> waiting = new HashSet<>();
    private boolean closed;

    synchronized boolean track(List<T> rows) {
        if (closed) return false;
        waiting.addAll(rows);
        return true;
    }

    synchronized boolean start(T row) {
        return waiting.remove(row);
    }

    synchronized List<T> close() {
        closed = true;
        var rows = List.copyOf(waiting);
        waiting.clear();
        return rows;
    }
}

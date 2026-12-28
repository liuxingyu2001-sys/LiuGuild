package com.liu.liuguild.war;

import com.liu.liuguild.db.GuildRepository.WarReward;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 只登记本进程已认领但尚未开始发放的行，停服与第一笔外部操作互斥。 */
final class WarRewardQueue {
    private final Set<WarReward> waiting = new HashSet<>();
    private boolean closed;

    synchronized boolean track(List<WarReward> rows) {
        if (closed) return false;
        waiting.addAll(rows);
        return true;
    }

    synchronized boolean start(WarReward row) {
        return waiting.remove(row);
    }

    synchronized List<WarReward> close() {
        closed = true;
        var rows = List.copyOf(waiting);
        waiting.clear();
        return rows;
    }
}

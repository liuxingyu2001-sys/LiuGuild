package com.liu.liuguild.war;

import com.liu.liuguild.LiuGuild;
import com.liurally.api.RallyLink;
import com.liurally.api.RallyLink.Ticket;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** 只由承办服汇总一次完整名单，普通战和赛季不能互相覆盖。 */
final class GuildRally {
    private final RallyLink link = new RallyLink("guild");
    private final Map<UUID, Ticket> previous = new HashMap<>();

    boolean enabled() { return link.enabled(); }
    boolean blocked(UUID player) { return link.blocked(player); }

    boolean admitted(String event, UUID player) {
        if (!enabled()) return true;
        Ticket ticket = ticket(event,player,false);
        return link.claim(player,ticket.token().toString(),false) == 1;
    }

    static Ticket ticket(String event, UUID player, boolean launch) {
        UUID token = UUID.nameUUIDFromBytes(("guild:" + event + ":" + player).getBytes(StandardCharsets.UTF_8));
        return new Ticket(player, token, launch);
    }

    static List<Ticket> merge(Collection<Ticket> requests) {
        Map<UUID, Ticket> result = new LinkedHashMap<>();
        Set<UUID> conflicts = new HashSet<>();
        for (Ticket request : requests) {
            Ticket previous = result.putIfAbsent(request.player(), request);
            if (previous != null && !previous.equals(request)) conflicts.add(request.player());
        }
        conflicts.forEach(result::remove);
        return List.copyOf(result.values());
    }

    static Set<UUID> qualified(List<SeasonRepository.Entry> entries, int minimum, int capacity) {
        Map<String, List<UUID>> groups = new HashMap<>();
        for (var entry : entries) {
            groups.computeIfAbsent(entry.guild(), key -> new ArrayList<>()).add(entry.player());
        }
        Set<UUID> result = new HashSet<>();
        for (List<UUID> team : groups.values()) {
            if (team.size() < minimum) continue;
            team.sort(UUID::compareTo);
            result.addAll(team.subList(0, Math.min(capacity, team.size())));
        }
        // 名额顺序与入场检查保持一致，已入场、已离场的成员不重复召集。
        for (var entry : entries) {
            if (!"REGISTERED".equals(entry.state())) result.remove(entry.player());
        }
        return result;
    }

    void publish(LiuGuild plugin, Collection<Ticket> requests) {
        if (!enabled()) return;
        Map<UUID, Ticket> next = new HashMap<>();
        for (Ticket ticket : merge(requests)) next.put(ticket.player(),ticket);
        previous.forEach((id,ticket) -> {
            if (next.containsKey(id)) return;
            if (plugin.rallyGuard(id)) next.put(id,new Ticket(id,ticket.token(),false));
            else link.cancel(id,ticket.token().toString());
        });
        for (Ticket t : next.values()) link.claim(t.player(), t.token().toString(), t.launch());
        previous.clear();
        previous.putAll(next);
    }
}

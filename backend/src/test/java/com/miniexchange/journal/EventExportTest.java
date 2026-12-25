package com.miniexchange.journal;

import com.miniexchange.config.MatchingEngineConfig;
import com.miniexchange.engine.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class EventExportTest {

    @TempDir Path dir;

    /** 받는 쪽은 CSV만 본다. CSV만으로 다시 만든 미체결 주문과 체결이 거래소의 실제 상태와 같아야 한다. */
    @Test
    void 내보낸_기록만으로_미체결_주문과_체결을_똑같이_되살릴_수_있다() throws Exception {
        ExchangeCore core = new ExchangeCore(CoreState.empty(), MatchingEngineConfig.newGuard());
        long trades = 0, halts = 0;
        try (Journal j = new Journal(dir)) {
            j.startSegment(core.state());
            long ts = 1_000;
            for (Command draft : Commands.random(3, 20_000)) {
                ts += 20;
                if (core.seq() % 6_000 == 5_999) { // 조각이 나뉘어도 이어져야 한다
                    j.sync();
                    j.startSegment(core.state());
                }
                if (core.viReleaseDue(ts)) {
                    Command release = Command.viRelease().at(core.seq() + 1, ts);
                    j.append(release);
                    trades += core.apply(release).trades().size();
                }
                Command c = draft.at(core.seq() + 1, ts);
                j.append(c);
                Outcome o = core.apply(c);
                trades += o.trades().size();
                if (o.vi() != null) halts++;
            }
            j.sync();
        }
        assertThat(halts).isPositive(); // VI 해제 때의 일괄 체결까지 지나갔는지

        Path csv = dir.resolve("events.csv");
        long rows = EventExport.export(dir, csv);
        List<String> lines = Files.readAllLines(csv);
        assertThat(lines).hasSize((int) rows + 1).startsWith(EventExport.HEADER);

        Map<Long, long[]> open = new TreeMap<>(); // 주문 → {계좌, 남은 수량}
        long traded = 0;
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            long id = Long.parseLong(f[3]), quantity = Long.parseLong(f[8]);
            switch (f[2]) {
                case "ORDER" -> open.put(id, new long[]{Long.parseLong(f[4]), quantity, f[6].equals("MARKET") ? 1 : 0});
                case "CANCEL" -> assertThat(open.remove(id)).startsWith(Long.parseLong(f[4]), quantity);
                case "TRADE" -> {
                    traded++;
                    fill(open, id, Long.parseLong(f[4]), quantity);
                    fill(open, Long.parseLong(f[9]), Long.parseLong(f[10]), quantity);
                }
                default -> throw new AssertionError(line);
            }
        }
        open.values().removeIf(o -> o[2] == 1); // 시장가 잔량은 호가창에 남지 않는다
        assertThat(traded).isEqualTo(trades).isPositive();
        assertThat(open.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue()[1])))
                .isEqualTo(core.state().openOrders().stream()
                        .collect(Collectors.toMap(CoreState.OpenOrder::id, CoreState.OpenOrder::remaining)));
    }

    private static void fill(Map<Long, long[]> open, long id, long account, long quantity) {
        long[] o = open.get(id);
        assertThat(o[0]).isEqualTo(account);
        if ((o[1] -= quantity) == 0) open.remove(id);
        else assertThat(o[1]).isPositive();
    }
}

package com.miniexchange.journal;

import com.miniexchange.config.MatchingEngineConfig;
import com.miniexchange.domain.OrderSide;
import com.miniexchange.engine.Command;
import com.miniexchange.engine.ExchangeCore;
import com.miniexchange.engine.Outcome;
import com.miniexchange.engine.Trade;
import com.miniexchange.journal.Journal.Segment;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 저널을 주문·체결·취소 기록(CSV)으로 내보낸다. 시장감시 같은 외부 분석용.
 *
 * 설계 결정:
 *   - DB가 아니라 저널을 다시 실행해서 만든다. DB에는 취소 시각이 따로 없고 이벤트 로그는 최근 것만 남지만,
 *     저널에는 모든 명령이 순서와 시각까지 남아 있다.
 *   - 서버의 API로는 열지 않는다. 계좌별 거래 내역은 공개할 자료가 아니므로 저널 파일을 가진 쪽만 뽑을 수 있다.
 */
public final class EventExport {

    /** TRADE의 order_id는 나중에 들어와 체결을 일으킨 주문, contra는 먼저 호가창에 있던 주문이다. */
    static final String HEADER = "seq,ts,event,order_id,account_id,side,type,price,quantity,contra_order_id,contra_account_id";

    private EventExport() {}

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            System.err.println("사용법: EventExport <저널 폴더> <만들 CSV 파일>");
            System.exit(2);
        }
        System.out.println(export(Path.of(args[0]), Path.of(args[1])) + "건을 내보냈습니다: " + args[1]);
    }

    /** 폴더에 남아 있는 가장 오래된 조각부터 끝까지 내보내고, 기록한 줄 수를 돌려준다. */
    public static long export(Path journalDir, Path target) throws IOException {
        List<Segment> segments = Journal.segments(journalDir);
        if (segments.isEmpty()) throw new IOException("저널 조각이 없습니다: " + journalDir);

        ExchangeCore core = new ExchangeCore(Journal.readHeader(segments.get(0)), MatchingEngineConfig.newGuard());
        long[] rows = {0};
        try (BufferedWriter file = Files.newBufferedWriter(target); PrintWriter out = new PrintWriter(file)) {
            out.print(HEADER + "\n");
            for (Segment s : segments) {
                Journal.read(s, c -> rows[0] += write(out, c, core.apply(c)));
            }
            if (out.checkError()) throw new IOException("파일에 쓰지 못했습니다: " + target);
        }
        return rows[0];
    }

    private static int write(PrintWriter out, Command c, Outcome o) {
        if (o.rejected()) return 0; // 거절된 주문은 시장에 나온 적이 없다
        int rows = 0;
        if (c.type() == Command.Type.SUBMIT) {
            var order = o.created();
            row(out, c, "ORDER", order.getId(), c.accountId(), c.side(), c.orderType().name(),
                    order.getPrice(), order.getQuantity(), "", "");
            rows++;
        }
        for (Trade t : o.trades()) {
            boolean buyIsLater = t.buyOrderId() > t.sellOrderId();
            row(out, c, "TRADE",
                    buyIsLater ? t.buyOrderId() : t.sellOrderId(),
                    buyIsLater ? t.buyAccountId() : t.sellAccountId(),
                    buyIsLater ? OrderSide.BUY : OrderSide.SELL, "", t.price(), t.quantity(),
                    buyIsLater ? t.sellOrderId() : t.buyOrderId(),
                    buyIsLater ? t.sellAccountId() : t.buyAccountId());
            rows++;
        }
        if (c.type() == Command.Type.CANCEL) {
            var order = o.updated().get(0);
            row(out, c, "CANCEL", order.getId(), order.getAccountId(), order.getSide(), "",
                    order.getPrice(), order.getRemainingQuantity(), "", "");
            rows++;
        }
        return rows;
    }

    private static void row(PrintWriter out, Command c, Object... values) {
        StringBuilder line = new StringBuilder().append(c.seq()).append(',').append(c.ts());
        for (Object v : values) line.append(',').append(v);
        out.print(line.append('\n'));
    }
}

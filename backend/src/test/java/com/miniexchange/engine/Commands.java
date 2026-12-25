package com.miniexchange.engine;

import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderType;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/** 테스트용 명령 만들기 */
public final class Commands {

    private static final AtomicLong SEQ = new AtomicLong();

    private Commands() {}

    public static Command buy(long account, long price, long qty) {
        return Command.submit(account, OrderSide.BUY, OrderType.LIMIT, price, qty, id());
    }

    public static Command sell(long account, long price, long qty) {
        return Command.submit(account, OrderSide.SELL, OrderType.LIMIT, price, qty, id());
    }

    public static Command marketBuy(long account, long qty) {
        return Command.submit(account, OrderSide.BUY, OrderType.MARKET, 0, qty, id());
    }

    public static Command marketSell(long account, long qty) {
        return Command.submit(account, OrderSide.SELL, OrderType.MARKET, 0, qty, id());
    }

    /**
     * 무작위 명령. 잔고 부족, 없는 계좌, 이미 끝난 주문 취소, VI 정지까지 골고루 섞이도록 잔고를 빠듯하게 준다.
     * seq와 ts는 붙어 있지 않다.
     */
    public static List<Command> random(long seed, int count) {
        Random r = new Random(seed);
        List<Command> list = new ArrayList<>();
        for (int i = 0; i < 8; i++) list.add(Command.openAccount("a" + i, 5_000_000, 100));
        while (list.size() < count) {
            int kind = r.nextInt(100);
            long account = 1 + r.nextInt(kind == 0 ? 12 : 8);
            OrderSide side = r.nextBoolean() ? OrderSide.BUY : OrderSide.SELL;
            long qty = 1 + r.nextInt(20);
            if (kind < 20) list.add(Command.cancel(1 + r.nextInt(list.size())));
            else if (kind < 30) list.add(Command.submit(account, side, OrderType.MARKET, 0, qty, id()));
            else list.add(Command.submit(account, side, OrderType.LIMIT,
                        50_000 + (r.nextInt(41) - 20) * 100L, qty, id()));
        }
        return list;
    }

    /** DB가 client_order_id의 중복을 막으므로 테스트 전체에서 겹치지 않게 한다. */
    private static String id() { return "t" + SEQ.incrementAndGet(); }
}

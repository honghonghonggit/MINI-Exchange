import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * 불공정거래를 흉내 내는 봇. Bots.java의 보통 투자자들 사이에 섞어 돌리고, 시장감시가 찾아내는지 본다. (Java 21 이상)
 *
 *   java tools/Bots.java --url http://localhost:8080 --bots 300 --rates 150 --seconds 600 --sizes wide
 *   java tools/MarketAbuse.java --url http://localhost:8080 --seconds 600 --out run
 *
 * - 스푸핑: 최우선 호가 바로 뒤에 큰 주문을 깔아 두고, 체결되기 전에 취소한다. 그사이 반대편에 작은 주문을 낸다.
 * - 레이어링: 여러 가격에 주문을 층층이 쌓았다가 모두 취소한다.
 * - 워시트레이딩: 자기 매도를 자기가 사는 혼자형과, 두 계좌가 짜고 주고받는 2인조형.
 * - 시장조성: 조작이 아니다. 양쪽에 여러 호가를 내고 계속 갱신해서, 정상인데도 레이어링처럼 보인다.
 *
 * 조작 계좌도 평소에는 보통 투자자처럼 거래한다(조작하는 동안에도 멈추지 않는다). 세기는 매번 무작위라 약한 조작도 섞인다.
 * 정답은 거래소에 알리지 않고 <out>-labels.csv(조작 주문)와 <out>-accounts.csv(계좌의 역할)에만 적는다.
 */
public class MarketAbuse {

    static final long TICK = 100;
    static final Pattern ID = Pattern.compile("\"id\":(\\d+)");
    static final Pattern BID = Pattern.compile("\"bids\":\\[\\{\"price\":(\\d+)");
    static final Pattern ASK = Pattern.compile("\"asks\":\\[\\{\"price\":(\\d+)");

    static final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static final List<String> labels = Collections.synchronizedList(new ArrayList<>());
    static final List<String> accounts = Collections.synchronizedList(new ArrayList<>());
    static final Map<String, Integer> episodesDone = new ConcurrentSkipListMap<>();
    static URI url;
    static long start, end; // System.nanoTime 기준

    record Quote(long bid, long ask) {
        boolean empty() { return bid < 0 || ask < 0; }
    }

    interface Episode { void run(Trader trader, Random rng, String label) throws Exception; }

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = new HashMap<>(Map.of("--url", "http://localhost:8080", "--seconds", "600",
                "--episodes", "20", "--makers", "5", "--seed", "1", "--out", "run"));
        for (int i = 0; i + 1 < args.length; i += 2) opt.put(args[i], args[i + 1]);
        url = URI.create(opt.get("--url"));
        int seconds = Integer.parseInt(opt.get("--seconds")), episodes = Integer.parseInt(opt.get("--episodes"));
        Random seeds = new Random(Long.parseLong(opt.get("--seed")));

        start = System.nanoTime();
        end = start + seconds * 1_000_000_000L;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < Integer.parseInt(opt.get("--makers")); i++) {
                Trader maker = new Trader("MAKER");
                long seed = seeds.nextLong();
                tasks.add(pool.submit(() -> { makeMarket(maker, new Random(seed)); return null; }));
            }
            schedule(pool, tasks, seeds, "SPOOFING", "spoof", episodes, seconds, MarketAbuse::spoof);
            schedule(pool, tasks, seeds, "LAYERING", "layer", episodes, seconds, MarketAbuse::layer);
            schedule(pool, tasks, seeds, "WASH_TRADING", "wash-self", episodes, seconds, (t, r, l) -> wash(t, t, r, l));
            schedule(pool, tasks, seeds, "WASH_TRADING", "wash-pair", episodes, seconds, null);
            for (Future<?> t : tasks) t.get(); // 봇 하나라도 오류로 멈췄으면 조용히 넘기지 않는다
        }
        write(opt.get("--out") + "-labels.csv", "order_id,label,episode_id", labels);
        write(opt.get("--out") + "-accounts.csv", "account_id,role", accounts);
        System.out.printf("조작 %s, 조작 주문 %d건%n", episodesDone, labels.size());
        System.exit(0);
    }

    /** 계좌 하나가 조작을 두 번씩 맡는다. 앞뒤 절반에 한 번씩이라 같은 계좌의 조작끼리 겹치지 않는다. */
    static void schedule(ExecutorService pool, List<Future<?>> tasks, Random seeds, String label, String name,
                         int episodes, int seconds, Episode episode) throws Exception {
        for (int a = 0; a * 2 < episodes; a++) {
            Trader trader = new Trader(name), partner = episode == null ? new Trader(name) : null;
            Episode run = episode != null ? episode : (t, r, l) -> wash(t, partner, r, l);
            for (Trader t : partner == null ? List.of(trader) : List.of(trader, partner)) {
                long seed = seeds.nextLong();
                tasks.add(pool.submit(() -> { tradeNormally(t, new Random(seed)); return null; }));
            }
            for (int half = 0; half < 2 && a * 2 + half < episodes; half++) {
                double at = 10 + half * seconds / 2.0 + seeds.nextDouble() * (seconds / 2.0 - 40);
                String id = "%s-%02d".formatted(name, a * 2 + half);
                Random rng = new Random(seeds.nextLong());
                tasks.add(pool.submit(() -> {
                    sleepUntil(start + (long) (at * 1e9));
                    run.run(trader, rng, label + "," + id);
                    episodesDone.merge(name, 1, Integer::sum);
                    return null;
                }));
            }
        }
    }

    // --- 조작 ---

    static void spoof(Trader t, Random rng, String label) throws Exception {
        boolean buy = rng.nextBoolean();
        int quantity = between(rng, 10, 90), orders = between(rng, 2, 4);
        Quote q = quote();
        long top = buy ? q.bid - TICK : q.ask + TICK;
        List<Long> fake = new ArrayList<>();
        for (int i = 0; i < orders; i++) fake.add(t.order(buy, top + (buy ? -1 : 1) * (i % 2) * TICK, quantity, label));
        // 가짜 주문이 가격을 밀어 주는 사이 반대편에서 실제로 거래하려는 주문
        q = quote();
        long real = t.order(!buy, buy ? q.ask : q.bid, between(rng, 1, 5), label);

        long until = System.nanoTime() + (long) (holdSeconds(rng) * 1e9);
        while (System.nanoTime() < until) {
            q = quote();
            if (buy ? q.bid <= top : q.ask >= top) break; // 내 가격까지 왔다. 체결되기 전에 뺀다
            Thread.sleep(50);
        }
        for (long id : fake) t.cancel(id);
        t.cancel(real);
    }

    static void layer(Trader t, Random rng, String label) throws Exception {
        boolean buy = rng.nextBoolean();
        int levels = between(rng, 3, 9), quantity = between(rng, 3, 20);
        Quote q = quote();
        long top = buy ? q.bid - TICK : q.ask + TICK;
        List<Long> fake = new ArrayList<>();
        for (int i = 0; i < levels; i++) {
            fake.add(t.order(buy, top + (buy ? -1 : 1) * i * TICK, quantity, label));
            Thread.sleep(between(rng, 20, 200));
        }
        Thread.sleep((long) (holdSeconds(rng) * 1000));
        for (long id : fake) {
            t.cancel(id);
            Thread.sleep(between(rng, 0, 50));
        }
    }

    /** a의 매도를 b가 산다. 2인조는 번갈아 역할을 바꿔 서로의 보유량을 제자리로 돌린다. a와 b가 같으면 혼자형이다. */
    static void wash(Trader a, Trader b, Random rng, String label) throws Exception {
        int trades = between(rng, 2, 8), quantity = between(rng, 3, 20);
        for (int i = 0; i < trades; i++) {
            Trader seller = i % 2 == 0 ? a : b, buyer = i % 2 == 0 ? b : a;
            // 남의 주문과 체결되지 않도록 매수와 매도 호가 사이가 빌 때를 기다린다.
            Quote q = quote();
            while (q.empty() || q.ask - q.bid < 2 * TICK) {
                if (System.nanoTime() > end) return;
                Thread.sleep(20);
                q = quote();
            }
            long sell = seller.order(false, q.ask - TICK, quantity, label);
            long buy = buyer.order(true, q.ask - TICK, quantity, label);
            seller.cancel(sell); // 그사이 남이 끼어들어 남은 것이 있으면 거둔다
            buyer.cancel(buy);
            Thread.sleep(between(rng, 100, 1500));
        }
    }

    /** 0.5~5초. 짧은 쪽이 더 많다. */
    static double holdSeconds(Random rng) { return 0.5 * Math.pow(10, rng.nextDouble()); }

    // --- 정상 거래 ---

    /** Bots.java의 보통 투자자와 같은 방식: 평균 2초에 한 번, 미체결이 5건을 넘으면 오래된 것부터 취소. */
    static void tradeNormally(Trader t, Random rng) throws Exception {
        ArrayDeque<Long> open = new ArrayDeque<>();
        while (true) {
            sleepUntil(System.nanoTime() + (long) (-Math.log(1 - rng.nextDouble()) * 2e9));
            if (System.nanoTime() > end) return;
            if (open.size() >= 5) {
                t.cancel(open.removeFirst());
                continue;
            }
            Quote q = quote();
            if (q.empty()) continue;
            boolean buy = rng.nextBoolean();
            long away = (rng.nextInt(20) - 1) * TICK, mid = (q.bid + q.ask) / 2 / TICK * TICK;
            open.addLast(t.order(buy, buy ? mid - away : mid + away, size(rng), null));
        }
    }

    /** Bots.java의 --sizes wide와 같은 분포. 보통 투자자도 가끔 크게 주문해야 수량만 보고 조작을 가려낼 수 없다. */
    static int size(Random rng) { return (int) Math.min(100, Math.pow(1 - rng.nextDouble(), -1 / 1.2)); }

    static void makeMarket(Trader t, Random rng) throws Exception {
        int levels = between(rng, 3, 6), quantity = between(rng, 5, 30);
        List<Long> quotes = new ArrayList<>();
        while (System.nanoTime() < end) {
            Quote q = quote();
            for (long id : quotes) t.cancel(id);
            quotes.clear();
            for (int i = 0; i < levels && !q.empty(); i++) {
                quotes.add(t.order(true, q.bid - i * TICK, quantity, null));
                quotes.add(t.order(false, q.ask + i * TICK, quantity, null));
            }
            Thread.sleep(between(rng, 1000, 4000));
        }
        for (long id : quotes) t.cancel(id);
    }

    // --- 거래소와 통신 ---

    static class Trader {
        final long account;

        Trader(String role) throws Exception {
            String body = send("POST", "/accounts", "{}", 201);
            account = number(ID, body);
            accounts.add(account + "," + role);
        }

        /** 받아들여지지 않은 주문(VI 정지, 잔고 부족)은 시장에 나오지 않으므로 -1을 돌려주고 정답에도 넣지 않는다. */
        long order(boolean buy, long price, int quantity, String label) throws Exception {
            String body = send("POST", "/orders", ("{\"accountId\":%d,\"side\":\"%s\",\"type\":\"LIMIT\",\"price\":%d,"
                    + "\"quantity\":%d}").formatted(account, buy ? "BUY" : "SELL", price, quantity), 201, 422);
            if (!body.contains("\"status\":\"OPEN\"") && !body.contains("\"status\":\"PARTIAL\"")
                    && !body.contains("\"status\":\"FILLED\"")) return -1;
            long id = number(ID, body);
            if (label != null) labels.add(id + "," + label);
            return id;
        }

        void cancel(long id) throws Exception {
            if (id >= 0) send("DELETE", "/orders/" + id, "", 204, 404); // 404: 이미 다 체결됐다
        }
    }

    static Quote quote() throws Exception {
        String book = send("GET", "/orderbook", "", 200);
        return new Quote(number(BID, book), number(ASK, book));
    }

    static String send(String method, String path, String body, int... expected) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(url.resolve(path))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        for (int s : expected) if (r.statusCode() == s) return r.body();
        throw new IOException(method + " " + path + " → " + r.statusCode() + " " + r.body());
    }

    static long number(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? Long.parseLong(m.group(1)) : -1;
    }

    static int between(Random rng, int low, int high) { return low + rng.nextInt(high - low + 1); }

    static void sleepUntil(long nanos) throws InterruptedException {
        long wait = nanos - System.nanoTime();
        if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
    }

    static void write(String file, String header, List<String> lines) throws IOException {
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(file)))) {
            out.print(header + "\n");
            for (String line : List.copyOf(lines)) out.print(line + "\n");
        }
    }
}

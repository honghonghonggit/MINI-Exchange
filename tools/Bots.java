import java.io.*;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;

/**
 * 가상 투자자 수천 명을 서버 밖에서 돌리며, 주문량을 단계별로 올려 한계를 찾는다. (Java 21 이상)
 *
 *   java tools/Bots.java --url http://localhost:8080 --bots 5000 --rates 1000,2000,4000 --seconds 15
 *
 * - 봇마다 계좌, 전략, HTTP 연결이 따로 있고 자기 미체결 주문을 관리한다(5건을 넘으면 오래된 것부터 취소).
 * - --rates 는 모든 봇을 합친 초당 요청 수(주문 + 취소)다. 서버가 느려져도 보내기로 한 시각은 늦추지 않고,
 *   응답 시간은 보내기로 했던 시각부터 잰다. 응답을 기다렸다가 보내면 느린 서버일수록 부하가 줄어
 *   실제보다 좋게 나오기 때문이다(coordinated omission).
 * - 막 켜진 서버는 JIT 컴파일이 CPU를 거의 다 쓰므로, 첫 주문량으로 --warmup 초 동안 돌린 뒤부터 잰다.
 * - --via session 이면 주문마다 HTTP 요청을 보내는 대신 /order-session 연결을 유지한 채 주고받는다.
 * - --sizes wide 면 지정가 수량이 1~5주로 고르지 않고, 대부분 작지만 가끔 수십 주가 나온다(MarketAbuse.java와 함께 쓸 때).
 * - 같은 --seed 면 봇들이 요청을 보낼 시각과 성향이 같다.
 */
public class Bots {

    static final long TICK = 100, START_PRICE = 50_000;
    static final int MAX_OPEN = 5;
    static final double WARMUP_SECONDS = 3; // 단계마다 앞부분은 재지 않는다

    enum Style { NOISE, REVERT, MOMENTUM, WHALE }

    /** 봇들이 함께 보는 시세. 한 스레드가 갱신한다. */
    record Market(long bid, long ask, long reference, long average, long trend) {
        long mid() { return bid > 0 && ask > 0 ? (bid + ask) / 2 : reference; }
    }

    static volatile Market market = new Market(0, 0, START_PRICE, START_PRICE, 0);
    static volatile long stepStart, measureFrom, stepEnd; // System.nanoTime 기준
    static volatile double perBotRate;
    static volatile Stats stats;
    static boolean wideSizes;

    static class Stats {
        final AtomicInteger orders = new AtomicInteger(), cancels = new AtomicInteger();
        final AtomicInteger doneInWindow = new AtomicInteger();
        final ConcurrentSkipListMap<String, Integer> others = new ConcurrentSkipListMap<>();
        final ConcurrentLinkedQueue<Long> latencies = new ConcurrentLinkedQueue<>();
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = new HashMap<>(Map.of("--url", "http://localhost:8080", "--bots", "5000",
                "--rates", "1000,2000,4000", "--seconds", "15", "--warmup", "30", "--seed", "1", "--via", "http"));
        opt.put("--sizes", "narrow");
        for (int i = 0; i + 1 < args.length; i += 2) opt.put(args[i], args[i + 1]);
        URI url = URI.create(opt.get("--url"));
        int seconds = Integer.parseInt(opt.get("--seconds")), count = Integer.parseInt(opt.get("--bots"));
        long seed = Long.parseLong(opt.get("--seed"));
        wideSizes = opt.get("--sizes").equals("wide");

        List<Bot> bots = new ArrayList<>();
        for (int i = 0; i < count; i++) bots.add(new Bot(i, url, seed, opt.get("--via").equals("session")));
        openAccounts(bots);
        System.out.printf("투자자 %d명 준비됨%n", count);
        Thread.ofPlatform().daemon().start(() -> watchMarket(url, seed));

        long orders = 0, cancels = 0;
        List<Integer> rates = new ArrayList<>(Arrays.stream(opt.get("--rates").split(",")).map(Integer::valueOf).toList());
        rates.add(0, rates.get(0));
        for (int step = 0; step < rates.size(); step++) {
            int rate = rates.get(step), measured = step == 0 ? Integer.parseInt(opt.get("--warmup")) : seconds;
            perBotRate = (double) rate / count;
            stats = new Stats();
            stepStart = System.nanoTime() + 200_000_000L;
            measureFrom = stepStart + (long) (WARMUP_SECONDS * 1e9);
            stepEnd = measureFrom + measured * 1_000_000_000L;
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (Bot b : bots) pool.submit(b::runStep);
            }
            if (step > 0) report(rate, seconds, stats);
            orders += stats.orders.get();
            cancels += stats.cancels.get();
            waitUntilProjected(url);
        }
        // 서버 쪽 기록과 맞춰 볼 수 있도록 성공 응답의 총수를 남긴다.
        System.out.printf("acknowledged orders=%d cancels=%d%n", orders, cancels);
        System.exit(0);
    }

    static void openAccounts(List<Bot> bots) throws Exception {
        var limit = new Semaphore(64);
        var failure = new AtomicReference<String>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Bot b : bots) pool.submit(() -> {
                limit.acquire();
                try {
                    Response r = b.http.send("POST", "/accounts", "{}");
                    if (r.status != 201) failure.set(r.status + " " + r.body);
                    else b.account = number(ID, r.body);
                    if (b.session != null) { // 봇마다 연결은 하나만 쥔다
                        b.http.close();
                        b.session.connect();
                    }
                } catch (IOException e) {
                    failure.set(e.toString());
                } finally {
                    limit.release();
                }
                return null;
            });
        }
        if (failure.get() != null) throw new IllegalStateException("계좌를 만들지 못함: " + failure.get());
    }

    static void report(int rate, int seconds, Stats s) {
        long[] l = s.latencies.stream().mapToLong(Long::longValue).sorted().toArray();
        System.out.printf(Locale.ROOT, "offered=%d/s done=%.0f/s p50=%.1fms p99=%.1fms max=%.1fms other=%s%n",
                rate, (double) s.doneInWindow.get() / seconds, at(l, .5), at(l, .99), at(l, 1), s.others);
    }

    static double at(long[] sorted, double q) {
        return sorted.length == 0 ? 0 : sorted[(int) Math.min(sorted.length - 1, sorted.length * q)] / 1e6;
    }

    /** 앞 단계에서 밀린 일이 다음 단계 결과에 섞이지 않게 한다. */
    static void waitUntilProjected(URI url) throws Exception {
        Http http = new Http(url);
        long giveUp = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < giveUp) {
            Response r = http.send("GET", "/metrics", "");
            if (number(LAG, r.body) == 0) return;
            Thread.sleep(200);
        }
        System.out.println("경고: DB 반영이 60초 안에 끝나지 않음");
    }

    static void watchMarket(URI url, long seed) {
        Http http = new Http(url);
        Random rng = new Random(seed);
        ArrayDeque<Long> recent = new ArrayDeque<>();
        double reference = START_PRICE;
        while (true) {
            try {
                String book = http.send("GET", "/orderbook", "").body;
                long bid = Math.max(0, number(BID, book)), ask = Math.max(0, number(ASK, book));
                long mid = bid > 0 && ask > 0 ? (bid + ask) / 2 : (long) reference;
                // 기준가는 천천히 떠다니되 실제 시장 가격에 끌려간다.
                reference = Math.max(TICK * 100, (reference + rng.nextGaussian() * 0.0005 * reference) * 0.9 + mid * 0.1);
                recent.addLast(mid);
                if (recent.size() > 20) recent.removeFirst();
                long average = (long) recent.stream().mapToLong(Long::longValue).average().orElse(mid);
                market = new Market(bid, ask, (long) reference, average, mid - recent.getFirst());
                Thread.sleep(200);
            } catch (Exception e) {
                try { Thread.sleep(500); } catch (InterruptedException ie) { return; }
            }
        }
    }

    static class Bot {
        final Http http;
        final OrderSession session; // null이면 HTTP로 주문한다
        final Random rng;
        final Style style;
        final ArrayDeque<Long> open = new ArrayDeque<>(); // 호가창에 남겨 둔 내 주문
        long account;

        Bot(int index, URI url, long seed, boolean viaSession) {
            http = new Http(url);
            session = viaSession ? new OrderSession(url) : null;
            rng = new Random(seed * 1_000_003 + index);
            int p = index % 100;
            style = p < 60 ? Style.NOISE : p < 80 ? Style.REVERT : p < 97 ? Style.MOMENTUM : Style.WHALE;
        }

        /** 요청 간격은 지수분포라, 많은 사람이 제각각 주문하는 것처럼 몰렸다 뜸했다 한다. */
        void runStep() {
            Stats s = stats;
            double due = stepStart;
            while (true) {
                due += -Math.log(1 - rng.nextDouble()) / perBotRate * 1e9;
                if (due >= stepEnd) return;
                try {
                    long wait = (long) due - System.nanoTime();
                    if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
                    // 한계를 크게 넘은 단계에서 밀린 요청을 끝없이 보내지 않는다. 못 보낸 것은 숨기지 않고 센다.
                    if (System.nanoTime() > stepEnd + 5_000_000_000L) {
                        s.others.merge("not-sent", 1, Integer::sum);
                        continue;
                    }
                    act(s, (long) due);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }

        void act(Stats s, long due) {
            boolean cancel = open.size() >= MAX_OPEN;
            String result;
            try {
                Response r;
                if (session != null) r = session.send(cancel ? "\"cancel\":" + open.removeFirst() : "\"order\":" + order());
                else r = cancel ? http.send("DELETE", "/orders/" + open.removeFirst(), "") : http.send("POST", "/orders", order());
                if (r.status == 201) {
                    s.orders.incrementAndGet();
                    if (r.body.contains("\"OPEN\"") || r.body.contains("\"PARTIAL\"")) open.addLast(number(ID, r.body));
                } else if (r.status == 204) {
                    s.cancels.incrementAndGet();
                }
                // 이미 체결돼 취소할 것이 없는 404, 잔고 부족 등의 422도 서버가 제대로 처리한 답이다.
                result = r.status < 300 || r.status == 422 || cancel && r.status == 404 ? null : "" + r.status;
            } catch (IOException e) {
                result = e.getClass().getSimpleName();
            }
            long now = System.nanoTime();
            if (result != null) {
                s.others.merge(result, 1, Integer::sum);
                return;
            }
            if (due >= measureFrom) s.latencies.add(now - due);
            if (now >= measureFrom && now < stepEnd) s.doneInWindow.incrementAndGet();
        }

        String order() {
            Market m = market;
            boolean buy = rng.nextBoolean();
            switch (style) {
                case WHALE -> { // 가끔만 크게 산다. 평소에는 다른 봇처럼 호가를 채운다.
                    if (rng.nextInt(10) == 0) return json(buy, "MARKET", 0, 50 + rng.nextInt(100));
                }
                case MOMENTUM -> {
                    if (Math.abs(m.trend) >= 2 * TICK) return json(m.trend > 0, "MARKET", 0, 1 + rng.nextInt(3));
                }
                case REVERT -> {
                    long gap = m.mid() - m.average;
                    if (Math.abs(gap) >= 2 * TICK) return json(gap < 0, "LIMIT", m.mid(), size());
                }
                case NOISE -> { }
            }
            long away = (rng.nextInt(20) - 1) * TICK; // 가끔은 반대편 호가를 넘겨 바로 체결된다
            return json(buy, "LIMIT", buy ? m.reference - away : m.reference + away, size());
        }

        /** wide는 10주 이상이 약 6%, 50주 이상이 약 1%다. */
        int size() {
            return wideSizes ? (int) Math.min(100, Math.pow(1 - rng.nextDouble(), -1 / 1.2)) : 1 + rng.nextInt(5);
        }

        String json(boolean buy, String type, long price, int quantity) {
            return "{\"accountId\":%d,\"side\":\"%s\",\"type\":\"%s\",\"price\":%d,\"quantity\":%d}".formatted(
                    account, buy ? "BUY" : "SELL", type, price / TICK * TICK, quantity);
        }
    }

    // --- HTTP: 봇 수천 개가 각자 연결을 쥐어도 부하 발생기가 먼저 지치지 않도록 최소한만 구현한다 ---

    record Response(int status, String body) {}

    static class Http {
        private final URI url;
        private Socket socket;
        private InputStream in;

        Http(URI url) { this.url = url; }

        Response send(String method, String path, String body) throws IOException {
            boolean ok = false;
            try {
                if (socket == null) {
                    socket = new Socket(url.getHost(), url.getPort() < 0 ? 80 : url.getPort());
                    socket.setTcpNoDelay(true);
                    socket.setSoTimeout(30_000);
                    in = new BufferedInputStream(socket.getInputStream(), 1024);
                }
                byte[] content = body.getBytes(StandardCharsets.UTF_8);
                String head = method + " " + path + " HTTP/1.1\r\nHost: " + url.getHost()
                        + "\r\nContent-Type: application/json\r\nContent-Length: " + content.length + "\r\n\r\n";
                ByteArrayOutputStream request = new ByteArrayOutputStream(256);
                request.writeBytes(head.getBytes(StandardCharsets.US_ASCII));
                request.writeBytes(content);
                socket.getOutputStream().write(request.toByteArray());
                Response r = read();
                ok = true;
                return r;
            } finally {
                if (!ok) close();
            }
        }

        private Response read() throws IOException {
            String line = line();
            int status = Integer.parseInt(line.substring(9, 12)), length = 0;
            boolean chunked = false, close = false;
            while (!(line = line()).isEmpty()) {
                String h = line.toLowerCase(Locale.ROOT);
                if (h.startsWith("content-length:")) length = Integer.parseInt(h.substring(15).trim());
                if (h.startsWith("transfer-encoding:")) chunked = h.contains("chunked");
                if (h.startsWith("connection:")) close = h.contains("close");
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            if (chunked) {
                int size;
                while ((size = Integer.parseInt(line().trim(), 16)) > 0) {
                    body.writeBytes(in.readNBytes(size));
                    line();
                }
                line();
            } else {
                body.writeBytes(in.readNBytes(length));
            }
            if (close) close();
            return new Response(status, body.toString(StandardCharsets.UTF_8));
        }

        private String line() throws IOException {
            StringBuilder s = new StringBuilder(64);
            for (int c; (c = in.read()) != '\n'; ) {
                if (c < 0) throw new EOFException();
                if (c != '\r') s.append((char) c);
            }
            return s.toString();
        }

        private void close() {
            try { if (socket != null) socket.close(); } catch (IOException ignored) { }
            socket = null;
        }
    }

    /** /order-session 연결 (WebSocket 클라이언트에서 필요한 부분만) */
    static class OrderSession {
        private final URI url;
        private Socket socket;
        private DataInputStream in;
        private long ref;

        OrderSession(URI url) { this.url = url; }

        Response send(String field) throws IOException {
            boolean ok = false;
            try {
                if (socket == null) connect();
                byte[] text = ("{\"ref\":" + ++ref + "," + field + "}").getBytes(StandardCharsets.UTF_8);
                // 클라이언트가 보내는 프레임은 마스크가 필수다. 값이 0이면 내용이 그대로다.
                ByteArrayOutputStream frame = new ByteArrayOutputStream(text.length + 8);
                frame.write(0x81);
                if (text.length < 126) frame.write(0x80 | text.length);
                else { frame.write(0x80 | 126); frame.write(text.length >> 8); frame.write(text.length); }
                frame.writeBytes(new byte[4]);
                frame.writeBytes(text);
                socket.getOutputStream().write(frame.toByteArray());

                int opcode = in.readUnsignedByte() & 0x0f, length = in.readUnsignedByte();
                if (length == 126) length = in.readUnsignedShort();
                String body = new String(in.readNBytes(length), StandardCharsets.UTF_8);
                if (opcode != 1 || number(REF, body) != ref) throw new IOException("예상하지 못한 응답: " + opcode + " " + body);
                ok = true;
                return new Response((int) number(STATUS, body), body);
            } finally {
                if (!ok && socket != null) { socket.close(); socket = null; }
            }
        }

        private void connect() throws IOException {
            socket = new Socket(url.getHost(), url.getPort() < 0 ? 80 : url.getPort());
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(30_000);
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1024));
            socket.getOutputStream().write(("GET /order-session HTTP/1.1\r\nHost: " + url.getHost()
                    + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: AAAAAAAAAAAAAAAAAAAAAA=="
                    + "\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            StringBuilder head = new StringBuilder();
            while (head.indexOf("\r\n\r\n") < 0) head.append((char) in.readUnsignedByte());
            if (!head.toString().startsWith("HTTP/1.1 101")) throw new IOException(head.substring(0, 12));
        }
    }

    static final Pattern REF = Pattern.compile("\"ref\":(\\d+)");
    static final Pattern STATUS = Pattern.compile("\"status\":(\\d+)");
    static final Pattern ID = Pattern.compile("\"id\":(\\d+)");
    static final Pattern LAG = Pattern.compile("\"projectionLag\":(\\d+)");
    static final Pattern BID = Pattern.compile("\"bids\":\\[\\{\"price\":(\\d+)");
    static final Pattern ASK = Pattern.compile("\"asks\":\\[\\{\"price\":(\\d+)");

    static long number(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? Long.parseLong(m.group(1)) : -1;
    }
}

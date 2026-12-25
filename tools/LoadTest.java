import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * 실행 중인 서버에 HTTP로 주문을 쏟아붓고 처리량과 응답 시간을 잰다. (Java 21 이상)
 *
 *   java tools/LoadTest.java --url http://localhost:8080 --seconds 10 --clients 1,32,128
 *
 * 각 클라이언트는 응답을 받아야 다음 주문을 낸다. 주문은 5만 원 ±200원의 지정가 매수·매도이고,
 * --cancel N 이면 N% 확률로 방금 낸 주문을 취소한다.
 * --acks 파일 을 주면 성공 응답을 받은 주문과, 처리 여부를 알 수 없게 된 주문을 한 줄씩 적는다(장애 시험용).
 */
public class LoadTest {

    static final Pattern ID = Pattern.compile("\"id\":(\\d+)");
    static final Pattern REMAINING = Pattern.compile("\"remainingQuantity\":(\\d+)");

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = new HashMap<>(Map.of("--url", "http://localhost:8080", "--seconds", "10",
                "--clients", "1,32,128", "--accounts", "200", "--cancel", "0"));
        for (int i = 0; i + 1 < args.length; i += 2) opt.put(args[i], args[i + 1]);
        String url = opt.get("--url");
        int seconds = Integer.parseInt(opt.get("--seconds")), cancel = Integer.parseInt(opt.get("--cancel"));
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        PrintWriter acks = opt.containsKey("--acks")
                ? new PrintWriter(Files.newBufferedWriter(Path.of(opt.get("--acks")), StandardOpenOption.CREATE, StandardOpenOption.APPEND), true)
                : null;

        // 계좌가 없던 이전 버전에는 /accounts가 없다. 그때는 accountId가 무시된다.
        List<Long> accounts = new ArrayList<>();
        for (int i = 0; i < Integer.parseInt(opt.get("--accounts")); i++) {
            HttpResponse<String> r = send(http, "POST", url + "/accounts", "{}");
            if (r.statusCode() != 201) break;
            accounts.add(find(ID, r.body()));
        }
        if (accounts.isEmpty()) accounts.add(1L);

        for (String level : opt.get("--clients").split(",")) {
            int clients = Integer.parseInt(level);
            var latencies = new ConcurrentLinkedQueue<Long>();
            var failures = new ConcurrentSkipListMap<String, Integer>();
            long end = System.nanoTime() + seconds * 1_000_000_000L;
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int c = 0; c < clients; c++) {
                    Random r = new Random(c * 31L + clients);
                    pool.submit(() -> {
                        while (System.nanoTime() < end) {
                            String body = "{\"accountId\":%d,\"side\":\"%s\",\"type\":\"LIMIT\",\"price\":%d,\"quantity\":%d}".formatted(
                                    accounts.get(r.nextInt(accounts.size())), r.nextBoolean() ? "BUY" : "SELL",
                                    50_000 + (r.nextInt(21) - 10) * 20, 1 + r.nextInt(10));
                            long start = System.nanoTime();
                            boolean accepted = false;
                            try {
                                HttpResponse<String> res = send(http, "POST", url + "/orders", body);
                                if (res.statusCode() != 201) {
                                    failures.merge("" + res.statusCode(), 1, Integer::sum);
                                    if (res.statusCode() == 504) log(acks, "unknown 0 0");
                                    if (res.statusCode() == 503) Thread.sleep(50); // 거절되면 잠시 쉬었다 다시 낸다
                                    continue;
                                }
                                accepted = true;
                                latencies.add(System.nanoTime() - start);
                                long id = find(ID, res.body());
                                log(acks, "order " + id + " " + find(REMAINING, res.body()));
                                if (r.nextInt(100) < cancel && send(http, "DELETE", url + "/orders/" + id, "").statusCode() == 204) {
                                    log(acks, "cancel " + id + " 0");
                                }
                            } catch (Exception e) {
                                failures.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                                if (acks != null) { // 장애 시험: 서버가 죽었으니 끝낸다
                                    if (!accepted) log(acks, "unknown 0 0");
                                    return;
                                }
                            }
                        }
                    });
                }
            }
            long[] sorted = latencies.stream().mapToLong(Long::longValue).sorted().toArray();
            int n = sorted.length;
            System.out.printf(Locale.ROOT, "clients=%d ok=%d rate=%d p50=%.1f p99=%.1f failures=%s%n", clients, n, n / seconds,
                    n == 0 ? 0 : sorted[n / 2] / 1e6, n == 0 ? 0 : sorted[(int) (n * 0.99)] / 1e6, failures);
        }
        if (acks != null) acks.close();
        System.exit(0);
    }

    static HttpResponse<String> send(HttpClient http, String method, String url, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static long find(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? Long.parseLong(m.group(1)) : -1;
    }

    static void log(PrintWriter w, String line) {
        if (w != null) synchronized (w) { w.println(line); }
    }
}

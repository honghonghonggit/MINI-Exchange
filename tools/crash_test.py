"""서버를 부하 도중에 강제 종료(kill -9)하고 다시 켜기를 반복하며, 성공으로 응답한 주문이 남아 있는지 확인한다.

    python tools/crash_test.py --jar backend/build/libs/mini-exchange-0.0.1-SNAPSHOT.jar \
        --db postgresql://postgres@localhost:5432/crashtest --rounds 20

psql과 Java 21이 필요하다. 시험용으로 만든 빈 DB를 지정할 것(주문이 계속 쌓인다).
프로세스 종료만 시험한다. 정전처럼 OS까지 죽는 상황은 fsync에 맡기며 여기서는 확인하지 못한다.
"""
import argparse, json, os, pathlib, random, shutil, subprocess, sys, tempfile, time, urllib.parse, urllib.request

ap = argparse.ArgumentParser()
ap.add_argument("--jar", required=True)
ap.add_argument("--db", required=True)
ap.add_argument("--rounds", type=int, default=20)
ap.add_argument("--port", type=int, default=18081)
ap.add_argument("--clients", default="64")
ap.add_argument("--seed", type=int, default=1)
args = ap.parse_args()

here = pathlib.Path(__file__).parent
work = pathlib.Path(tempfile.mkdtemp(prefix="crash-test-"))
url = f"http://localhost:{args.port}"
rng = random.Random(args.seed)
db = urllib.parse.urlsplit(args.db)
jdbc = f"jdbc:postgresql://{db.hostname}:{db.port or 5432}{db.path}?user={db.username}" + (f"&password={db.password}" if db.password else "")
env = dict(os.environ, SPRING_PROFILES_ACTIVE="prod", DATABASE_URL=jdbc, JOURNAL_DIR=str(work / "journal"),
           SIMULATOR_ENABLED="false", PORT=str(args.port), EXCHANGE_INITIALCASH="100000000000", EXCHANGE_INITIALSHARES="1000000")


def sql(q):
    out = subprocess.run(["psql", args.db, "-At", "-c", q], capture_output=True, text=True, check=True).stdout
    return [line.split("|") for line in out.splitlines()]


def get(path):
    with urllib.request.urlopen(url + path, timeout=30) as r:
        return json.load(r)


def start():
    log = open(work / "server.log", "a")
    p = subprocess.Popen(["java", "-Xmx1g", "-jar", args.jar], env=env, stdout=log, stderr=log)
    for _ in range(240):
        try:
            get("/health")
            return p
        except OSError:
            if p.poll() is not None:
                sys.exit(f"서버가 뜨지 않음: {work / 'server.log'}")
            time.sleep(0.25)
    sys.exit("서버 시작 시간 초과")


def check(acked, cancelled):
    """되살아난 서버를 검사해 문제 목록을 돌려준다."""
    problems = []
    while get("/metrics")["projectionLag"] > 0:
        time.sleep(0.05)
    rows = {int(i): (s, int(r)) for i, s, r in sql("SELECT id, status, remaining_quantity FROM orders")}
    lost = [i for i in acked if i not in rows]
    if lost:
        problems.append(f"성공으로 응답했는데 사라진 주문 {len(lost)}건")
    if any(i in rows and rows[i][1] > r for i, r in acked.items()):
        problems.append("응답보다 체결이 줄어든 주문이 있음")
    if any(rows.get(i, ("",))[0] != "CANCELLED" for i in cancelled):
        problems.append("취소로 응답했는데 취소되지 않은 주문이 있음")
    for name, q in {
        "잔량과 체결 합이 다른 주문": """SELECT count(*) FROM orders o LEFT JOIN (SELECT id, sum(q) f FROM
            (SELECT buy_order_id id, quantity q FROM executions UNION ALL SELECT sell_order_id, quantity FROM executions) t
            GROUP BY id) x USING (id) WHERE o.status <> 'REJECTED' AND o.quantity - o.remaining_quantity <> coalesce(x.f, 0)""",
        "빠진 체결 번호": "SELECT coalesce(max(id), 0) - count(*) FROM executions",
        "현금 총량 차이": "SELECT (SELECT coalesce(sum(cash), 0) FROM accounts) - issued_cash FROM engine_state",
        "주식 총량 차이": "SELECT (SELECT coalesce(sum(shares), 0) FROM accounts) - issued_shares FROM engine_state",
    }.items():
        value = sql(q)[0][0]
        if float(value) != 0:
            problems.append(f"{name}: {value}")
    replay = get("/replay")
    if not replay["matched"]:
        problems.append(f"저널 재생 결과가 DB와 다름: {replay}")
    book = get("/orderbook")
    in_book = sum(x["orderCount"] for x in book["bids"] + book["asks"])
    is_open = sum(1 for s, _ in rows.values() if s in ("OPEN", "PARTIAL"))
    if in_book != is_open:
        problems.append(f"호가창 {in_book}건, DB 미체결 {is_open}건")
    return problems


acks_file, acked, cancelled = work / "acks.txt", {}, set()
failed = 0
server = start()
for n in range(1, args.rounds + 1):
    acks_file.unlink(missing_ok=True)
    load = subprocess.Popen(["java", str(here / "LoadTest.java"), "--url", url, "--seconds", "30", "--clients", args.clients,
                             "--accounts", "20", "--cancel", "20", "--acks", str(acks_file)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    while not acks_file.exists():
        time.sleep(0.05)
    time.sleep(rng.uniform(1.0, 3.5))
    server.kill()  # Linux·macOS는 SIGKILL, Windows는 TerminateProcess
    server.wait()
    load.wait()
    fresh = 0
    for line in acks_file.read_text().splitlines():
        kind, oid, remaining = line.split()
        if kind == "order":
            acked[int(oid)] = int(remaining)
            fresh += 1
        else:
            cancelled.add(int(oid))
    server = start()
    recovered = int([l for l in (work / "server.log").read_text().splitlines() if "복구 완료" in l][-1].split("저널 ")[1].split("건")[0])
    problems = check(acked, cancelled)
    failed += bool(problems)
    print(f"{n:3d}회 성공 응답 {fresh:6d}건, 저널에서 복구 {recovered:5d}건 → {'; '.join(problems) or '이상 없음'}", flush=True)

server.terminate()
server.wait()
print(f"\n강제 종료 {args.rounds}회 중 문제 {failed}회, 성공 응답 누적 주문 {len(acked)}건, 취소 {len(cancelled)}건")
if failed:
    print(f"기록: {work}")
else:
    shutil.rmtree(work)
sys.exit(bool(failed))

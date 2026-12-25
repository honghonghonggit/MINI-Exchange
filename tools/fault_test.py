"""주문이 몰리는 중에 장애를 무작위로 일으키고, 매번 주문·체결·잔고가 맞는지 확인한다.

    python tools/fault_test.py --jar backend/build/libs/mini-exchange-0.0.1-SNAPSHOT.jar \
        --db postgresql://postgres@localhost:5432/faulttest --rounds 30

psql과 Java 21이 필요하다. 시험용으로 만든 빈 DB를 지정할 것(주문이 계속 쌓인다).
같은 --seed 면 장애의 종류와 길이가 같다. --only kill,db-cut 처럼 종류를 고를 수 있다.

  kill         서버를 강제 종료(kill -9)하고 다시 켠다. 절반은 저널 끝에 쓰다 만 기록을 덧붙인다
  db-cut       DB 연결을 모두 끊고 잠시 새 연결도 받지 않는다
  db-freeze    DB와의 통신이 아무 신호 없이 멈춘다. 멈춘 연결은 끝내 되살아나지 않는다
  db-reply     DB는 저장을 끝냈는데 그 답만 사라진다
  db-cut+kill  DB가 끊긴 동안 서버까지 죽는다
  pause        서버 프로세스가 몇 초 멈췄다 이어진다 (Linux·macOS)
  disk-full    저널을 더 쓸 수 없게 된다. 서버는 접수를 멈춰야 하고, 다시 켜면 이어져야 한다 (Linux)

DB 장애는 서버와 DB 사이에 둔 중계기로 만들므로 DB 자체는 건드리지 않는다.
프로세스 종료만 시험한다. 정전처럼 OS까지 죽는 상황은 fsync에 맡기며 여기서는 확인하지 못한다.
"""
import argparse, collections, http.client, json, os, pathlib, random, shutil, signal, socket, subprocess, sys, tempfile, threading, time
import urllib.error, urllib.parse, urllib.request

ALL = ["kill", "db-cut", "db-freeze", "db-reply", "db-cut+kill", "pause", "disk-full"]
RECOVERY_LIMIT = 60  # 장애가 끝난 뒤 이 시간 안에 스스로 정상으로 돌아와야 한다
CAUGHT_UP = 5_000    # 주문이 계속 들어오는 중이라 DB 반영이 완전히 0이 되지는 않는다

ap = argparse.ArgumentParser()
ap.add_argument("--jar", required=True)
ap.add_argument("--db", required=True)
ap.add_argument("--rounds", type=int, default=30)
ap.add_argument("--only", default=",".join(ALL))
ap.add_argument("--port", type=int, default=18081)
ap.add_argument("--clients", default="64")
ap.add_argument("--seed", type=int, default=1)
args = ap.parse_args()
kinds = args.only.split(",")
if unknown_kinds := set(kinds) - set(ALL):
    sys.exit(f"모르는 장애 종류: {unknown_kinds}")

here = pathlib.Path(__file__).parent
work = pathlib.Path(tempfile.mkdtemp(prefix="fault-test-"))
url = f"http://localhost:{args.port}"
rng = random.Random(args.seed)
db = urllib.parse.urlsplit(args.db)


class DbProxy:
    """서버와 DB 사이의 중계기. mode를 바꿔 장애를 만든다."""

    def __init__(self):
        self.mode = "pass"
        self.links = []
        self.listener = socket.create_server(("localhost", 0), backlog=50)
        self.port = self.listener.getsockname()[1]
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            client, _ = self.listener.accept()
            if self.mode == "cut":
                client.close()
                continue
            link = {"client": client, "db": socket.create_connection((db.hostname, db.port or 5432)), "frozen": self.mode == "freeze"}
            self.links.append(link)
            for src, dst in (("client", "db"), ("db", "client")):
                threading.Thread(target=self.pump, args=(link, src, dst), daemon=True).start()

    def pump(self, link, src, dst):
        try:
            while data := link[src].recv(65536):
                if link["frozen"] or (self.mode == "drop-reply" and src == "db"):
                    continue  # 받은 척만 하고 버린다
                link[dst].sendall(data)
        except OSError:
            pass
        if not link["frozen"]:  # 멈춘 연결은 상대에게 끊겼다는 것도 알리지 않는다
            self.close(link)

    @staticmethod
    def close(link):
        for side in ("client", "db"):
            try:
                link[side].shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            link[side].close()

    def cut(self):
        self.mode = "cut"
        for link in self.links:
            if not link["frozen"]:
                self.close(link)

    def freeze(self):
        self.mode = "freeze"
        for link in self.links:
            link["frozen"] = True

    def restore(self):
        self.mode = "pass"


proxy = DbProxy()
jdbc = f"jdbc:postgresql://localhost:{proxy.port}{db.path}?user={db.username}" + (f"&password={db.password}" if db.password else "")
env = dict(os.environ, SPRING_PROFILES_ACTIVE="prod", DATABASE_URL=jdbc, JOURNAL_DIR=str(work / "journal"),
           SIMULATOR_ENABLED="false", PORT=str(args.port), EXCHANGE_INITIALCASH="100000000000", EXCHANGE_INITIALSHARES="1000000")


def sql(q):
    out = subprocess.run(["psql", args.db, "-At", "-c", q], capture_output=True, text=True, check=True).stdout
    return [line.split("|") for line in out.splitlines()]


def get(path, timeout=30):
    with urllib.request.urlopen(url + path, timeout=timeout) as r:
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


def kill(p):
    p.kill()  # Linux·macOS는 SIGKILL, Windows는 TerminateProcess
    p.wait()


class Viewers(threading.Thread):
    """화면을 보는 사람들. DB를 읽는 조회가 밀려 주문까지 막히는지 보려고 함께 돌린다."""

    def __init__(self):
        super().__init__(daemon=True)
        self.on = True

    def run(self):
        while self.on:
            threading.Thread(target=self.look, daemon=True).start()
            time.sleep(0.05)

    @staticmethod
    def look():
        try:
            get("/trades", 60)
        except (OSError, ValueError, http.client.HTTPException): # 읽는 도중 서버가 죽는 것도 시험의 일부다
            pass


def projected():
    return int(sql("SELECT last_seq FROM engine_state")[0][0])


def order_works():
    """새 계좌를 만들고 주문까지 되는지 본다."""
    try:
        def post(path, body):
            req = urllib.request.Request(url + path, json.dumps(body).encode(), {"Content-Type": "application/json"})
            with urllib.request.urlopen(req, timeout=5) as r:
                return json.load(r)
        account = post("/accounts", {})["id"]
        o = post("/orders", {"accountId": account, "side": "BUY", "type": "LIMIT", "price": 1, "quantity": 1})
        acked[o["id"]] = 1
        return True
    except (OSError, ValueError):
        unknown[0] += 1
        return False


def wait_healthy():
    """장애가 끝난 뒤 정상으로 돌아오기까지 걸린 시간. 돌아오지 못하면 None.

    밀린 양만 보면 주문이 적을 때 DB가 아직 멈춰 있어도 정상으로 보이므로, DB에 새로 저장되는지도 확인한다."""
    begin, before = time.time(), projected()
    while time.time() - begin < RECOVERY_LIMIT:
        try:
            if get("/metrics", 5)["projectionLag"] < CAUGHT_UP and order_works() and projected() > before:
                return time.time() - begin
        except (OSError, ValueError):
            pass
        time.sleep(0.2)
    return None


def check():
    """서버가 조용할 때 검사한다. 부하를 끈 뒤에도 이미 도착한 주문이 늦게 처리될 수 있어,
    검사하는 사이에 상태가 바뀌었으면 결과를 버리고 다시 한다."""
    while True:
        before = projected()
        problems = inspect()
        after = projected()
        if after == before and get("/metrics")["projectionLag"] == 0:
            return problems
        if problems:
            print(f"    검사 중 {before}→{after}번으로 바뀌어 다시 검사 (버린 결과: {'; '.join(problems)})", flush=True)


def inspect():
    """서버와 DB를 검사해 문제 목록을 돌려준다."""
    problems = []
    end = time.time() + 30
    while get("/metrics")["projectionLag"] > 0:
        if time.time() > end:
            return ["DB 반영이 30초 안에 끝나지 않음"]
        time.sleep(0.05)
    rows = {int(i): (s, int(r)) for i, s, r in sql("SELECT id, status, remaining_quantity FROM orders")}
    lost = [i for i in acked if i not in rows]
    if lost:
        problems.append(f"성공으로 응답했는데 사라진 주문 {len(lost)}건")
    if any(i in rows and rows[i][1] > r for i, r in acked.items()):
        problems.append("응답보다 체결이 줄어든 주문이 있음")
    if any(rows.get(i, ("",))[0] != "CANCELLED" for i in cancelled):
        problems.append("취소로 응답했는데 취소되지 않은 주문이 있음")
    unexplained = sum(1 for i, (s, _) in rows.items() if s != "REJECTED" and i not in acked)
    if unexplained > unknown[0]:
        problems.append(f"거절했다고 답했는데 처리된 주문이 있음 ({unexplained}건 > 결과를 모르는 {unknown[0]}건)")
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
    replay = get("/replay", 60)
    if not replay["matched"]:
        problems.append(f"저널 재생 결과가 DB와 다름: {replay}")
    book = get("/orderbook")
    in_book = sum(x["orderCount"] for x in book["bids"] + book["asks"])
    is_open = sum(1 for s, _ in rows.values() if s in ("OPEN", "PARTIAL"))
    if in_book != is_open:
        problems.append(f"호가창 {in_book}건, DB 미체결 {is_open}건")
    return problems


def read_acks():
    """부하 발생기의 기록을 옮기고 새로 성공한 주문 수를 돌려준다."""
    fresh = 0
    lines = acks_file.read_text().split("\n")[:-1]  # 줄바꿈까지 쓰지 못한 마지막 줄은 '모름'에 들어간다
    for line in lines:
        kind, oid, remaining = line.split()
        if kind == "order":
            acked[int(oid)] = int(remaining)
            fresh += 1
        elif kind == "cancel":
            cancelled.add(int(oid))
        else:
            unknown[0] += 1
    acks_file.unlink()
    return fresh


def last_segment():
    return max((work / "journal").glob("*.journal"))


def inject(kind):
    """장애를 일으키고 끝낸다. (서버, 재시작했는지, 문제 목록)"""
    global server
    problems = []
    length = rng.uniform(1, 8)
    if kind.startswith("db"):
        if kind == "db-freeze":
            proxy.freeze()
        elif kind == "db-reply":
            proxy.mode = "drop-reply"
            time.sleep(1)
            proxy.cut()
        else:
            proxy.cut()
        time.sleep(length)
        if kind == "db-cut+kill":
            kill(server)
        proxy.restore()
    elif kind == "kill":
        kill(server)
        if rng.random() < 0.5:
            with open(last_segment(), "ab") as f:
                f.write((100).to_bytes(4, "big") + rng.randbytes(rng.randrange(1, 90)))
    elif kind == "pause":
        os.kill(server.pid, signal.SIGSTOP)
        time.sleep(length)
        os.kill(server.pid, signal.SIGCONT)
    elif kind == "disk-full":
        import resource
        limit = last_segment().stat().st_size + rng.randrange(1, 5_000)
        resource.prlimit(server.pid, resource.RLIMIT_FSIZE, (limit, limit))
        end = time.time() + 15
        while True:
            try:
                get("/health")
            except urllib.error.HTTPError as e:
                if e.code != 503:
                    problems.append(f"/health가 {e.code}")
                break
            if time.time() > end:
                problems.append("저널을 쓸 수 없는데 15초가 지나도 정상이라고 답함")
                break
            time.sleep(0.2)
        kill(server)
    if server.poll() is not None:
        server = start()
    return problems


acks_file = work / "acks.txt"
acked, cancelled, unknown = {}, set(), [0]
rounds, failures, slowest = collections.Counter(), collections.Counter(), collections.defaultdict(float)
order = [kinds[i % len(kinds)] for i in range(args.rounds)]
rng.shuffle(order)
server = start()
for n, kind in enumerate(order, 1):
    load = subprocess.Popen(["java", str(here / "LoadTest.java"), "--url", url, "--seconds", "600", "--clients", args.clients,
                             "--accounts", "20", "--cancel", "20", "--acks", str(acks_file)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    while not acks_file.exists():
        time.sleep(0.05)
    viewers = Viewers()
    viewers.start()
    time.sleep(rng.uniform(1.0, 3.0))
    problems = inject(kind)
    took = wait_healthy()
    viewers.on = False
    load.kill()
    load.wait()
    unknown[0] += int(args.clients)  # 부하 발생기를 끄는 순간 답을 기다리던 주문
    fresh = read_acks()
    if took is None:
        problems.append(f"장애가 끝나고 {RECOVERY_LIMIT}초가 지나도 정상으로 돌아오지 않음")
        kill(server)
        server = start()
    problems += check()
    rounds[kind] += 1
    failures[kind] += bool(problems)
    slowest[kind] = max(slowest[kind], took or RECOVERY_LIMIT)
    print(f"{n:3d}회 {kind:12s} 성공 응답 {fresh:6d}건, 정상까지 {f'{took:4.1f}초' if took is not None else '실패'}"
          f" → {'; '.join(problems) or '이상 없음'}", flush=True)

server.terminate()
server.wait()
print()
for kind in rounds:
    print(f"{kind:12s} {rounds[kind]:3d}회 중 문제 {failures[kind]}회, 정상까지 최대 {slowest[kind]:.1f}초")
print(f"성공 응답 누적: 주문 {len(acked)}건, 취소 {len(cancelled)}건")
if sum(failures.values()):
    print(f"기록: {work}")
else:
    shutil.rmtree(work)
sys.exit(bool(sum(failures.values())))

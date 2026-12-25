package com.miniexchange.journal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderType;
import com.miniexchange.engine.Command;
import com.miniexchange.engine.CoreState;
import lombok.extern.slf4j.Slf4j;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

import static java.nio.file.StandardOpenOption.*;

/**
 * 명령 저널: 접수한 명령을 순서대로 적는 추가 전용 파일.
 *
 * 설계 결정:
 *   - "접수"로 응답하기 전에 fsync까지 끝낸다. 프로세스나 OS가 죽어도 접수한 주문은 남는다.
 *   - 여러 명령을 모아 fsync 한 번으로 처리한다(group commit). 주문마다 fsync하면 디스크가 곧 한계가 된다.
 *   - 조각(segment) 파일의 첫 레코드에 그 시점의 전체 상태를 담는다. 조각 하나만 있어도 재생을 시작할 수 있고,
 *     DB에 반영이 끝난 오래된 조각을 지울 수 있다.
 *   - 레코드마다 길이와 CRC를 둔다. 쓰다가 죽어 잘린 꼬리는 CRC가 맞지 않아 버려지는데,
 *     fsync 전에 죽은 것이므로 접수로 응답한 적이 없는 명령이다.
 *
 * 쓰기 메서드는 매칭 스레드만 부른다.
 */
@Slf4j
public class Journal implements Closeable {

    /** 조각 파일. firstSeq는 이 조각에 담길 첫 명령의 번호. */
    public record Segment(Path path, long firstSeq) {}

    private static final String SUFFIX = ".journal";
    private static final int HEADER = 8;              // 길이(4) + CRC(4)
    private static final int MAX_RECORD = 256 * 1024 * 1024;
    private static final int BUFFER = 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path dir;
    private final String owner;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER);

    private FileChannel out;
    private long recordsInSegment;

    public Journal(Path dir) throws IOException {
        this.dir = dir;
        Files.createDirectories(dir);
        lockChannel = FileChannel.open(dir.resolve("lock"), CREATE, WRITE);
        FileLock acquired;
        try {
            acquired = lockChannel.tryLock();
        } catch (OverlappingFileLockException e) {
            acquired = null;
        }
        if (acquired == null) {
            lockChannel.close();
            throw new IOException("다른 서버가 저널을 쓰고 있습니다: " + dir);
        }
        lock = acquired;

        Path id = dir.resolve("owner");
        if (!Files.exists(id)) writeAtomically(id, UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        owner = Files.readString(id).trim();
    }

    /** 이 저널의 식별자. DB에 적힌 값과 같을 때만 저널의 꼬리를 이어 재생한다. */
    public String owner() { return owner; }

    // --- 쓰기 ---

    /** 현재 상태를 머리에 담은 새 조각을 연다. 이후 append는 이 파일로 간다. */
    public void startSegment(CoreState state) throws IOException {
        if (out != null) out.close();
        Path path = dir.resolve(String.format("%020d%s", state.seq() + 1, SUFFIX));
        byte[] body = JSON.writeValueAsBytes(state);
        ByteBuffer record = ByteBuffer.allocate(HEADER + body.length);
        putRecord(record, body);
        writeAtomically(path, record.array()); // 머리가 반만 쓰인 조각은 생기지 않는다
        out = FileChannel.open(path, WRITE, APPEND);
        buffer.clear();
        recordsInSegment = 0;
    }

    public void append(Command c) throws IOException {
        byte[] body = encode(c);
        if (buffer.remaining() < HEADER + body.length) flush();
        putRecord(buffer, body);
        recordsInSegment++;
    }

    /** 지금까지 append한 명령을 디스크에 확정한다. 이 호출이 돌아온 뒤에만 접수로 응답할 수 있다. */
    public void sync() throws IOException {
        flush();
        out.force(false);
    }

    public long recordsInSegment() { return recordsInSegment; }

    private void flush() throws IOException {
        buffer.flip();
        while (buffer.hasRemaining()) out.write(buffer);
        buffer.clear();
    }

    /** DB 반영이 끝난 seq까지만 담긴 조각을 지우되, 리플레이용으로 최근 keep개는 남긴다. */
    public void prune(long projectedSeq, int keep) throws IOException {
        List<Segment> all = segments();
        for (int i = 0; i + keep < all.size() && all.get(i + 1).firstSeq() <= projectedSeq + 1; i++) {
            Files.deleteIfExists(all.get(i).path());
        }
    }

    // --- 읽기 (쓰는 중인 조각도 다른 스레드에서 읽을 수 있다) ---

    public List<Segment> segments() throws IOException { return segments(dir); }

    public static List<Segment> segments(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith(SUFFIX))
                    .sorted()
                    .map(p -> new Segment(p, Long.parseLong(p.getFileName().toString().replace(SUFFIX, ""))))
                    .toList();
        }
    }

    public static CoreState readHeader(Segment segment) throws IOException {
        try (DataInputStream in = open(segment)) {
            return header(in, segment);
        }
    }

    /** 조각의 명령을 순서대로 넘긴다. 잘리거나 깨진 레코드를 만나면 거기서 멈춘다. */
    public static void read(Segment segment, Consumer<Command> consumer) throws IOException {
        try (DataInputStream in = open(segment)) {
            header(in, segment);
            byte[] body;
            while ((body = readRecord(in)) != null) consumer.accept(decode(body));
        }
    }

    private static DataInputStream open(Segment s) throws IOException {
        return new DataInputStream(new BufferedInputStream(Files.newInputStream(s.path()), 1 << 16));
    }

    private static CoreState header(DataInputStream in, Segment s) throws IOException {
        byte[] body = readRecord(in);
        if (body == null) throw new IOException("저널 조각의 머리가 깨졌습니다: " + s.path());
        return JSON.readValue(body, CoreState.class);
    }

    private static byte[] readRecord(DataInputStream in) throws IOException {
        try {
            int length = in.readInt();
            int crc = in.readInt();
            if (length <= 0 || length > MAX_RECORD) return null;
            byte[] body = in.readNBytes(length); // 길이 값이 깨졌어도 실제 있는 만큼만 읽는다
            return body.length == length && crc(body) == crc ? body : null;
        } catch (EOFException e) {
            return null;
        }
    }

    // --- 소유권이 넘어간 저널 ---

    /**
     * 다른 서버가 DB를 이어받은 뒤라면 이 저널의 꼬리는 갈라진 과거라 이어 재생하면 안 된다.
     * 지우지 않고 하위 폴더로 옮겨 사람이 확인할 수 있게 한다.
     */
    public Path archive() throws IOException {
        Path target = Files.createDirectory(dir.resolve("orphaned-" + System.currentTimeMillis()));
        for (Segment s : segments()) Files.move(s.path(), target.resolve(s.path().getFileName()));
        return target;
    }

    @Override
    public void close() throws IOException {
        if (out != null) out.close();
        lock.release();
        lockChannel.close();
    }

    // --- 형식 ---

    private static void putRecord(ByteBuffer target, byte[] body) {
        target.putInt(body.length).putInt(crc(body)).put(body);
    }

    private static int crc(byte[] body) {
        CRC32C crc = new CRC32C();
        crc.update(body);
        return (int) crc.getValue();
    }

    static byte[] encode(Command c) {
        byte[] text = c.text().getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(8 * 8 + 3 + text.length)
                .putLong(c.seq()).putLong(c.ts())
                .put((byte) c.type().ordinal())
                .put((byte) (c.side() == null ? -1 : c.side().ordinal()))
                .put((byte) (c.orderType() == null ? -1 : c.orderType().ordinal()))
                .putLong(c.accountId()).putLong(c.price()).putLong(c.quantity()).putLong(c.orderId())
                .putLong(c.cash()).putLong(c.shares())
                .put(text).array();
    }

    static Command decode(byte[] body) {
        ByteBuffer b = ByteBuffer.wrap(body);
        long seq = b.getLong(), ts = b.getLong();
        Command.Type type = Command.Type.values()[b.get()];
        int side = b.get(), orderType = b.get();
        long account = b.getLong(), price = b.getLong(), quantity = b.getLong(), orderId = b.getLong();
        long cash = b.getLong(), shares = b.getLong();
        String text = new String(body, b.position(), b.remaining(), StandardCharsets.UTF_8);
        return new Command(seq, ts, type, account,
                side < 0 ? null : OrderSide.values()[side],
                orderType < 0 ? null : OrderType.values()[orderType],
                price, quantity, orderId, text, cash, shares);
    }

    /** 임시 파일에 쓰고 fsync한 뒤 이름을 바꾼다. 폴더까지 fsync해야 파일이 생겼다는 사실도 남는다. */
    private void writeAtomically(Path path, byte[] content) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try (FileChannel ch = FileChannel.open(tmp, CREATE, TRUNCATE_EXISTING, WRITE)) {
            ByteBuffer b = ByteBuffer.wrap(content);
            while (b.hasRemaining()) ch.write(b);
            ch.force(true);
        }
        Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (FileChannel d = FileChannel.open(dir, READ)) {
            d.force(true);
        } catch (IOException e) {
            log.debug("폴더 fsync를 지원하지 않는 환경(Windows): {}", e.getMessage());
        }
    }
}

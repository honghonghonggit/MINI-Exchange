package com.miniexchange.journal;

import com.miniexchange.engine.Command;
import com.miniexchange.engine.Commands;
import com.miniexchange.engine.CoreState;
import com.miniexchange.journal.Journal.Segment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JournalTest {

    @TempDir Path dir;

    private static List<Command> commands(int n) {
        List<Command> drafts = Commands.random(7, n), out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(drafts.get(i).at(i + 1, 1_000 + i));
        return out;
    }

    private static List<Command> read(Segment s) throws IOException {
        List<Command> out = new ArrayList<>();
        Journal.read(s, out::add);
        return out;
    }

    private Segment write(List<Command> commands) throws IOException {
        try (Journal j = new Journal(dir)) {
            j.startSegment(CoreState.empty());
            for (Command c : commands) j.append(c);
            j.sync();
            return j.segments().get(0);
        }
    }

    @Test
    void 쓴_그대로_읽힌다() throws IOException {
        List<Command> commands = new ArrayList<>(commands(20_000)); // 버퍼(1MB)를 넘기는 양
        commands.set(3, Command.openAccount("한글 계좌", 1, 2).at(4, 1_003));
        Segment s = write(commands);
        assertThat(read(s)).isEqualTo(commands);
        assertThat(Journal.readHeader(s)).isEqualTo(CoreState.empty());
    }

    /** 쓰는 도중 어느 바이트에서 죽더라도, 온전히 쓰인 명령까지만 정확히 읽혀야 한다. */
    @Test
    void 어느_위치에서_잘려도_온전한_명령까지만_읽는다() throws IOException {
        List<Command> commands = commands(12);
        Segment s = write(commands);
        byte[] full = Files.readAllBytes(s.path());
        int[] ends = new int[commands.size() + 1];
        ends[commands.size()] = full.length;
        for (int i = commands.size(); i > 0; i--) ends[i - 1] = ends[i] - 8 - Journal.encode(commands.get(i - 1)).length;

        for (int cut = ends[0]; cut <= full.length; cut++) {
            Files.write(s.path(), Arrays.copyOf(full, cut));
            int whole = 0;
            while (whole < commands.size() && ends[whole + 1] <= cut) whole++;
            assertThat(read(s)).as("%d바이트에서 잘림", cut).isEqualTo(commands.subList(0, whole));
        }
    }

    @Test
    void 내용이_깨진_명령은_읽지_않는다() throws IOException {
        List<Command> commands = commands(12);
        Segment s = write(commands);
        byte[] bytes = Files.readAllBytes(s.path());
        bytes[bytes.length - 5] ^= 1;
        Files.write(s.path(), bytes);
        assertThat(read(s)).isEqualTo(commands.subList(0, 11));
    }

    @Test
    void 같은_폴더를_두_서버가_동시에_쓸_수_없다() throws IOException {
        try (Journal first = new Journal(dir)) {
            assertThatThrownBy(() -> new Journal(dir)).isInstanceOf(IOException.class);
        }
        new Journal(dir).close(); // 닫으면 다시 열 수 있다
    }

    @Test
    void DB에_반영되지_않은_조각은_지우지_않는다() throws IOException {
        try (Journal j = new Journal(dir)) {
            for (long seq : new long[]{0, 10, 20, 30}) j.startSegment(at(seq)); // 1~10, 11~20, 21~30, 31~
            j.prune(19, 1);
            assertThat(j.segments()).extracting(Segment::firstSeq).containsExactly(11L, 21L, 31L);
            j.prune(1_000, 2);
            assertThat(j.segments()).extracting(Segment::firstSeq).containsExactly(21L, 31L);
        }
    }

    private static CoreState at(long seq) {
        return new CoreState(new CoreState.Scalars(seq, 0, 1, 1, 1, 0, 0, 0, 0, 0, false, 0), List.of(), List.of());
    }
}

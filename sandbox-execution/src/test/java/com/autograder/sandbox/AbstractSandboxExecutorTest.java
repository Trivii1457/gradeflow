package com.autograder.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Behavior every {@link SandboxExecutor} must have; subclasses supply the executor and skip when unavailable. */
abstract class AbstractSandboxExecutorTest {

    protected SandboxExecutor executor;
    protected SandboxProperties props;

    /** Skips the test (assumption) when the backend is unavailable. */
    abstract SandboxExecutor create(SandboxProperties props);

    @BeforeEach
    void setUp() {
        props = new SandboxProperties();
        executor = create(props);
    }

    @Test
    void runsEachStdinInOrder() {
        List<SandboxResult> r = executor.run(Map.of("main.py", "print(int(input())*2)\n"), List.of("2", "5"));
        assertThat(r).hasSize(2);
        assertThat(r.get(0).stdout()).isEqualTo("4\n");
        assertThat(r.get(1).stdout()).isEqualTo("10\n");
        assertThat(r).allMatch(x -> x.exitCode() == 0 && !x.timedOut());
    }

    @Test
    void importsClassesFromOtherFiles() {
        Map<String, String> files = Map.of(
                "main.py", "from modelos.cuenta import Cuenta\nprint(Cuenta(7).saldo)\n",
                "modelos/cuenta.py", "class Cuenta:\n    def __init__(self, s):\n        self.saldo = s\n");
        SandboxResult r = executor.run(files, List.of("")).get(0);
        assertThat(r.exitCode()).isZero();
        assertThat(r.stdout()).isEqualTo("7\n");
    }

    @Test
    void infiniteLoopTimesOutOnlyThatCase() {
        props.setTestSeconds(1);
        List<SandboxResult> r = executor.run(
                Map.of("main.py", "if input() == 'loop':\n    while True: pass\nprint('ok')\n"),
                List.of("loop", "fine"));
        assertThat(r.get(0).timedOut()).isTrue();
        assertThat(r.get(1).timedOut()).isFalse();
        assertThat(r.get(1).exitCode()).isZero();
        assertThat(r.get(1).stdout()).isEqualTo("ok\n");
    }

    @Test
    void endlessOutputIsTruncated() {
        SandboxResult r = executor.run(Map.of("main.py", "while True: print('x')\n"), List.of("")).get(0);
        assertThat(r.stdout().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(16384);
        assertThat(r.stdout()).isNotEmpty();
    }

    @Test
    void nulAndInvalidUtf8AreSanitized() {
        SandboxResult r = executor.run(
                Map.of("main.py", "import sys\nsys.stdout.buffer.write(b'a\\x00\\xffb')\n"), List.of("")).get(0);
        assertThat(r.stdout()).doesNotContain("\u0000").startsWith("a").endsWith("b");
    }

    @Test
    void casesDoNotShareFiles() {
        String main = "import os\nif input() == '1':\n    open('leak.txt', 'w').write('x')\nelse:\n"
                + "    print(os.path.exists('leak.txt'))\n";
        List<SandboxResult> r = executor.run(Map.of("main.py", main), List.of("1", "2"));
        assertThat(r.get(1).stdout()).isEqualTo("False\n");
    }

    @Test
    void detachedProcessDoesNotSurviveIntoNextCase() {
        String main = "import os, subprocess, sys\n"
                + "if input() == '1':\n"
                + "    subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)  # LEFTOVER'],"
                + " start_new_session=True)\n"
                + "else:\n"
                + "    n = 0\n"
                + "    for p in os.listdir('/proc'):\n"
                + "        try:\n"
                + "            n += b'LEFTOVER' in open('/proc/' + p + '/cmdline', 'rb').read()\n"
                + "        except OSError:\n"
                + "            pass\n"
                + "    print(n)\n";
        List<SandboxResult> r = executor.run(Map.of("main.py", main), List.of("1", "2"));
        assertThat(r.get(1).stdout()).isEqualTo("0\n");
    }

    @Test
    void excessiveMemoryIsAResultNotAnException() {
        List<SandboxResult> r = executor.run(
                Map.of("main.py", "if input() == 'big':\n    x = b'x' * (1 << 30)\nprint('ok')\n"),
                List.of("big", "small"));
        assertThat(r.get(0).exitCode()).isNotZero();
        assertThat(r.get(1).stdout()).isEqualTo("ok\n");
    }

    @Test
    void syntaxErrorIsAResultNotAnException() {
        SandboxResult r = executor.run(Map.of("main.py", "def broken(:\n"), List.of("")).get(0);
        assertThat(r.exitCode()).isEqualTo(1);
        assertThat(r.stderr()).contains("SyntaxError");
    }

    @Test
    void studentCodeCannotReadTheRunner() { // it holds the stdin of every case
        String main = """
                import os
                for f in (lambda p: os.listdir(p + '/fd'), lambda p: open(p + '/mem', 'rb')):
                    try:
                        f('/proc/%d' % os.getppid())
                        print('readable')
                    except PermissionError:
                        print('blocked')
                """;
        assertThat(executor.run(Map.of("main.py", main), List.of("")).get(0).stdout()).isEqualTo("blocked\nblocked\n");
    }

    @Test
    void networkIsUnavailable() {
        String main = "import socket\ntry:\n    socket.create_connection(('1.1.1.1', 80), 2)\n    print('open')\n"
                + "except OSError:\n    print('blocked')\n";
        assertThat(executor.run(Map.of("main.py", main), List.of("")).get(0).stdout()).isEqualTo("blocked\n");
    }

    @Test
    void largePayloadDoesNotDeadlock() {
        Map<String, String> files = Map.of("main.py", "print('ok')\n", "data.txt", "x".repeat(600_000));
        assertThat(executor.run(files, List.of("")).get(0).stdout()).isEqualTo("ok\n");
    }

    @Test
    void emptyStdinsIsRejected() {
        assertThatThrownBy(() -> executor.run(Map.of("main.py", ""), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void oversizedResultIsInfrastructureFailure() {
        props.setMaxResultBytes(10);
        assertThatThrownBy(() -> executor.run(Map.of("main.py", "print('ok')"), List.of("")))
                .isInstanceOf(SandboxException.class);
    }
}

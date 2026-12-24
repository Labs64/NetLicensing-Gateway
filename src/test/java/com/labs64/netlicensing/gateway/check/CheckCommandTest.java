package com.labs64.netlicensing.gateway.check;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class CheckCommandTest {

    private static final String EXAMPLE = "src/main/resources/sources/example.yaml";
    private static final String FASTSPRING = "src/main/resources/sources/fastspring.yaml";

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    private int check(final String... args) {
        return CheckCommand.run(args, new PrintStream(bytes, true, StandardCharsets.UTF_8));
    }

    private String output() {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void printsTheOperationsOfASample() {
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt", "--products", "pro=E1")).isZero();

        assertThat(output()).contains("create licensee cust-7", "create license 1001-pro-1 template=E1",
                "create license 1001-pro-2 template=E1");
    }

    @Test
    void printsNoLogLines(final CapturedOutput log) {
        check("check", EXAMPLE, "samples/example/purchase.txt");

        assertThat(log.getAll()).doesNotContain("MappingEngine");
    }

    @Test
    void anyProductIsAcceptedWithoutAProductMap() {
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt")).isZero();

        assertThat(output()).contains("create license 1001-pro-1");
    }

    @Test
    void unmappedProductFails() {
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt", "--products", "basic=E1")).isEqualTo(1);

        assertThat(output()).contains("unmapped product pro");
    }

    @Test
    void existingEntitiesCanBeDeclared() {
        assertThat(check("check", FASTSPRING, "samples/fastspring/charge-completed.json", "--products",
                "pro-monthly=E2", "--existing", "acc-1")).isZero();
        assertThat(check("check", FASTSPRING, "samples/fastspring/return-created.json", "--existing",
                "ord-1-cloud-storage-1")).isZero();

        assertThat(output()).contains("create license ord-2-pro-monthly-1", "set licensee acc-1 fsSeq_sub-1=2",
                "deactivate license ord-1-cloud-storage-1");
    }

    @Test
    void skippedEventsAreReported() {
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt")).isZero();
        final String body = "samples/fastspring/order-completed.json";
        assertThat(check("check", FASTSPRING, body)).isZero();
        assertThat(output()).contains("event evt-order-1 order.completed");
    }

    @Test
    void badInputExits1WithAMessage() {
        assertThat(check("check")).isEqualTo(1);
        assertThat(check("check", "nope.yaml", "samples/example/purchase.txt")).isEqualTo(1);
        assertThat(check("check", EXAMPLE, "samples/fastspring/order-completed.json")).isEqualTo(1);
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt", "--colour", "red")).isEqualTo(1);

        assertThat(output()).contains("Usage", "nope.yaml", "--colour");
    }
}

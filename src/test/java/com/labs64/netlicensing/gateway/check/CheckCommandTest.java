package com.labs64.netlicensing.gateway.check;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.labs64.netlicensing.gateway.Databases;
import com.labs64.netlicensing.gateway.ledger.GrantRequest;
import com.labs64.netlicensing.gateway.ledger.Ledger;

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

        check("check", FASTSPRING, "samples/fastspring/return-created.json");

        assertThat(log.getAll()).isEmpty();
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
        assertThat(check("check", FASTSPRING, "samples/fastspring/order-completed.json", "--existing",
                "acc-1,ord-1-cloud-storage-1")).isZero();
        assertThat(output()).contains("create license ord-1-cloud-storage-2").doesNotContain("create licensee");

        assertThat(check("check", FASTSPRING, "samples/fastspring/return-created.json", "--existing",
                "ord-1-cloud-storage-1")).isZero();
        assertThat(output()).contains("deactivate license ord-1-cloud-storage-1").doesNotContain("waiting");
    }

    @Test
    void anExistingLicenseIsDeactivatedByARefundInTheSameSample(@TempDir final Path directory) throws Exception {
        final String order = Files.readString(Path.of("samples/fastspring/order-completed.json")).strip();
        final String refund = Files.readString(Path.of("samples/fastspring/return-created.json")).strip();
        final int first = order.indexOf('{', 1);
        final Path both = directory.resolve("both.json");
        // the refund first, so that the last license is looked up without being created
        Files.writeString(both, refund.substring(0, refund.lastIndexOf(']')) + "," + order.substring(first));

        assertThat(check("check", FASTSPRING, both.toString(), "--existing", "ord-1-cloud-storage-3")).isZero();
        assertThat(output()).contains("create license ord-1-cloud-storage-2",
                "deactivate license ord-1-cloud-storage-3").doesNotContain("Failed");
    }

    @Test
    void aRefundWithoutItsPurchaseIsNamedAsWaiting() {
        assertThat(check("check", FASTSPRING, "samples/fastspring/return-created.json")).isZero();

        assertThat(output()).contains("event evt-return-1 return.created",
                "waiting ord-1-cloud-storage: purchase not found");
    }

    @Test
    void aChargebackThatRevokesNothingFailsTheCheck() {
        assertThat(check("check", FASTSPRING, "samples/fastspring/chargeback-created.json")).isEqualTo(1);

        assertThat(output()).contains("Failed: nothing to deactivate at fastspring.yaml:");
    }

    @Test
    void aSyncThatFailsFailsTheCheck(@TempDir final Path directory) throws Exception {
        final Path mapping = directory.resolve("clash.yaml");
        Files.writeString(mapping, """
                source: clash
                verify: { type: token, header: X-T }
                events: { each: body.events, id: event.id, type: event.type }
                on:
                  one: [ { license.create: { licensee: event.acc, number: '"o"', product: '"a"', quantity: '1' } } ]
                  two: [ { license.create: { licensee: event.acc, number: '"o-1"', product: '"a"' } } ]
                """);
        final Path sample = directory.resolve("sample.json");
        Files.writeString(sample, """
                {"events": [{"id": "1", "type": "one", "acc": "c1"}, {"id": "2", "type": "two", "acc": "c2"}]}
                """);

        assertThat(check("check", mapping.toString(), sample.toString())).isEqualTo(1);
        assertThat(output()).contains("Failed: o-1: license belongs to another licensee");
    }

    @Test
    void aLargePurchaseIsShownInFull(@TempDir final Path directory) throws Exception {
        final Path sample = directory.resolve("large.txt");
        Files.writeString(sample, Files.readString(Path.of("samples/example/purchase.txt")).strip()
                .replace("quantity=2", "quantity=60"));

        assertThat(CheckCommand.run(new String[] { "check", EXAMPLE, sample.toString() },
                new PrintStream(bytes, true, StandardCharsets.UTF_8),
                Instant.parse("2026-12-25T10:00:00.123456789Z"))).isZero();

        assertThat(output().lines().filter(line -> line.contains("create license "))).hasSize(60);
    }

    @Test
    void aGrantThatIsStillDueIsAFailure() {
        final DataSource database = Databases.h2();
        final Ledger ledger = new Ledger(database);
        ledger.grant(new GrantRequest("s", "o1-a", "c1", "a", "E1", Map.of(), 1, true));

        assertThat(CheckCommand.failures(database)).containsExactly("o1-a: not finished");

        final Instant now = Instant.now();
        ledger.syncFailed(ledger.dueGrants(now, 1).getFirst(), "Timeout", now);
        assertThat(CheckCommand.failures(database)).containsExactly("o1-a: Timeout");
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

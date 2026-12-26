package com.labs64.netlicensing.gateway.licensing;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.labs64.netlicensing.gateway.NlicStubs;

class NetLicensingAdapterTest {

    @RegisterExtension
    static final WireMockExtension NLIC = WireMockExtension.newInstance().build();

    private final NetLicensingAdapter adapter = new NetLicensingAdapter(java.time.Duration.ofSeconds(10));

    private static Account account() {
        return new Account(NLIC.baseUrl() + "/core/v2/rest", "key-1");
    }

    private static final Map<String, String> LICENSEE = Map.of("number", "L1", "active", "true",
            "productNumber", "P1", "fsSeq_s1", "2");
    private static final Map<String, String> LICENSE = Map.of("number", "N1", "active", "false",
            "licenseeNumber", "L1", "licenseTemplateNumber", "E1", "gwDeactivatedBy", "r1");

    @Test
    void readsLicenseeAndLicense() {
        NLIC.stubFor(get(urlPathEqualTo("/core/v2/rest/licensee/L1")).willReturn(NlicStubs.item("Licensee", LICENSEE)));
        NLIC.stubFor(get(urlPathEqualTo("/core/v2/rest/license/N1")).willReturn(NlicStubs.item("License", LICENSE)));

        assertThat(adapter.findLicensee(account(), "L1").orElseThrow().properties()).containsEntry("fsSeq_s1", "2");
        assertThat(adapter.findLicense(account(), "N1")).contains(new LicenseState(false, "r1", "L1", "E1"));
    }

    @Test
    void missingEntityIsEmpty() {
        NLIC.stubFor(get(urlPathEqualTo("/core/v2/rest/license/N1"))
                .willReturn(NlicStubs.error(400, "NotFoundException", "no license")));

        assertThat(adapter.findLicense(account(), "N1")).isEmpty();
    }

    @Test
    void outageIsNotMissing() {
        NLIC.stubFor(get(urlPathEqualTo("/core/v2/rest/license/N1"))
                .willReturn(NlicStubs.error(500, "ServiceException", "boom")));

        assertThatThrownBy(() -> adapter.findLicense(account(), "N1")).isInstanceOf(LicensingException.class)
                .hasMessageContaining("500");
    }

    @Test
    void createsAndReportsDuplicates() {
        NLIC.stubFor(post(urlPathEqualTo("/core/v2/rest/licensee"))
                .willReturn(NlicStubs.item("Licensee", LICENSEE)));
        NLIC.stubFor(post(urlPathEqualTo("/core/v2/rest/license"))
                .willReturn(NlicStubs.error(400, "DuplicateEntityException", "exists")));

        assertThat(adapter.createLicensee(account(), "P1", "L1", Map.of("aliases", "[\"a@x.test\"]")))
                .isEqualTo(CreateResult.CREATED);
        assertThat(adapter.createLicense(account(), "L1", "E1", "N1", Map.of("startDate", "now")))
                .isEqualTo(CreateResult.EXISTS);

        assertThat(form("/core/v2/rest/licensee")).contains("number=L1", "productNumber=P1",
                "aliases=[\"a@x.test\"]");
        assertThat(form("/core/v2/rest/license")).contains("number=N1", "licenseeNumber=L1",
                "licenseTemplateNumber=E1", "startDate=now", "active=true");
    }

    @Test
    void visibilityAndNameOfANewLicenseComeFromTheTemplateUnlessTheMappingSetsThem() {
        NLIC.stubFor(post(urlPathEqualTo("/core/v2/rest/license"))
                .willReturn(NlicStubs.error(400, "DuplicateEntityException", "exists")));

        adapter.createLicense(account(), "L1", "E1", "N1", Map.of());
        adapter.createLicense(account(), "L1", "E1", "N2", Map.of("name", "Seat", "hidden", "true"));

        final var forms = NLIC.findAll(postRequestedFor(urlPathEqualTo("/core/v2/rest/license"))).stream()
                .map(request -> URLDecoder.decode(request.getBodyAsString(), StandardCharsets.UTF_8)).toList();
        assertThat(forms.get(0)).doesNotContain("hidden=", "name=");
        assertThat(forms.get(1)).contains("name=Seat", "hidden=true");
    }

    private static String form(final String path) {
        final String body = NLIC.findAll(postRequestedFor(urlPathEqualTo(path))).getFirst().getBodyAsString();
        return URLDecoder.decode(body, StandardCharsets.UTF_8);
    }

    @Test
    void readsTemplateType() {
        NLIC.stubFor(get(urlPathEqualTo("/core/v2/rest/licensetemplate/E1")).willReturn(NlicStubs
                .item("LicenseTemplate", Map.of("number", "E1", "active", "true", "licenseType", "TIMEVOLUME",
                        "productModuleNumber", "M1"))));

        assertThat(adapter.isTimeVolume(account(), "E1")).isTrue();
    }

    @Test
    void updatesLicenseeProperty() {
        NLIC.stubFor(post(urlPathEqualTo("/core/v2/rest/licensee/L1"))
                .willReturn(NlicStubs.item("Licensee", LICENSEE)));

        adapter.setLicenseeProperty(account(), "L1", "fsSeq_s1", "3");

        assertThat(form("/core/v2/rest/licensee/L1")).isEqualTo("fsSeq_s1=3");
    }

    @Test
    void deactivateSendsActiveFalseAndReasonOnly() {
        NLIC.stubFor(post(urlPathEqualTo("/core/v2/rest/license/N1"))
                .willReturn(NlicStubs.item("License", LICENSE)));

        adapter.deactivateLicense(account(), "N1", "r1");

        assertThat(form("/core/v2/rest/license/N1").split("&"))
                .containsExactlyInAnyOrder("active=false", "gwDeactivatedBy=r1");
    }

    @Test
    void deactivatingAMissingLicenseIsToldApart() {
        NLIC.stubFor(post(urlPathEqualTo("/core/v2/rest/license/N1"))
                .willReturn(NlicStubs.error(400, "NotFoundException", "no license")));
        NLIC.stubFor(post(urlPathEqualTo("/core/v2/rest/license/N2"))
                .willReturn(NlicStubs.error(500, "ServiceException", "boom")));

        assertThatThrownBy(() -> adapter.deactivateLicense(account(), "N1", "r1"))
                .isInstanceOfSatisfying(LicensingException.class, e -> assertThat(e.isNotFound()).isTrue());
        assertThatThrownBy(() -> adapter.deactivateLicense(account(), "N2", "r1"))
                .isInstanceOfSatisfying(LicensingException.class, e -> assertThat(e.isNotFound()).isFalse());
    }

    @Test
    void specialCharactersInNumbersArriveIntact() {
        final String path = "/core/v2/rest/license/o1-a%2Fb%20c%26d%3Fe%23-1";
        NLIC.stubFor(get(urlEqualTo(path)).willReturn(NlicStubs.item("License", LICENSE)));

        assertThat(adapter.findLicense(account(), "o1-a/b c&d?e#-1")).isPresent();
        NLIC.verify(getRequestedFor(urlEqualTo(path))
                .withHeader("Authorization", equalTo("Basic YXBpS2V5OmtleS0x")));
    }

    @Test
    void otherErrorsThrowWithoutServerText() {
        NLIC.stubFor(post(urlPathEqualTo("/core/v2/rest/licensee"))
                .willReturn(NlicStubs.error(400, "IllegalArgumentException", "bad jane@x.test key-1")));

        assertThatThrownBy(() -> adapter.createLicensee(account(), "P1", "L1", Map.of()))
                .isInstanceOf(LicensingException.class).satisfies(e -> {
                    final StringWriter trace = new StringWriter();
                    e.printStackTrace(new PrintWriter(trace));
                    assertThat(trace.toString()).contains("IllegalArgumentException")
                            .doesNotContain("jane@x.test", "key-1");
                });
    }

    @Test
    void aStalledServerCallIsAbandoned() {
        NLIC.stubFor(get(urlPathEqualTo("/core/v2/rest/license/N1"))
                .willReturn(NlicStubs.item("License", LICENSE).withFixedDelay(5_000)));
        final NetLicensingAdapter impatient = new NetLicensingAdapter(java.time.Duration.ofMillis(300));
        final long started = System.nanoTime();

        assertThatThrownBy(() -> impatient.findLicense(account(), "N1")).isInstanceOf(LicensingException.class)
                .hasMessageContaining("Timeout");
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(3));
    }

    @Test
    void unreachableServerThrows() {
        assertThatThrownBy(() -> adapter.findLicense(new Account("http://localhost:1", "k"), "N1"))
                .isInstanceOf(LicensingException.class);
    }
}

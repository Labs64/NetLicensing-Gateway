package com.labs64.netlicensing.gateway.ledger;

import static com.labs64.netlicensing.gateway.support.Jdbc.utc;
import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.labs64.netlicensing.gateway.support.Counts;
import com.labs64.netlicensing.gateway.support.Jdbc;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * What was bought and revoked, which licenses exist, and what other systems will hear about. Every public method is one
 * transaction, or part of the caller's.
 */
@Component
public class Ledger implements LedgerWriter {

    private static final Logger LOG = LoggerFactory.getLogger(Ledger.class);
    private static final TypeReference<LinkedHashMap<String, String>> TEXTS = new TypeReference<>() {
    };
    private static final Pattern SUFFIXED = Pattern.compile("(.+)-([1-9][0-9]{0,3})", Pattern.DOTALL);
    /** How the keys of problems start that end with more than what the problem is about. */
    private static final String LINK = "link:";
    private static final String WAITING_GROUP = "waiting:group:";
    private static final String OWED = """
            SELECT CASE WHEN EXISTS (SELECT 1 FROM revocation r
                                     WHERE r.source = g.source AND r.grant_number = g.number AND r.units IS NULL) THEN 0
                        ELSE GREATEST(0, g.bought - COALESCE((SELECT SUM(r.units) FROM revocation r
                                     WHERE r.source = g.source AND r.grant_number = g.number), 0)) END
            FROM license_grant g WHERE g.id = :id
            """;
    /** The pause between two looks for a license that may still appear. */
    private static final Duration LOOK_AGAIN = Duration.ofMinutes(5);

    private final JsonMapper json = JsonMapper.builder().build();
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    public Ledger(final DataSource dataSource) {
        this.jdbc = Jdbc.client(dataSource);
        this.transaction = Jdbc.transaction(dataSource);
    }

    /** The same operations, remembering which grants the event touched. */
    public LedgerWriter forEvent(final long eventRow) {
        return new EventWriter(eventRow);
    }

    // what events record

    @Override
    public void customer(final String source, final String productNumber, final String number, final String alias,
            final Map<String, String> properties) {
        transaction.executeWithoutResult(status -> {
            final Customer known = lockCustomer(source, number);
            jdbc.sql("""
                    UPDATE customer SET product_number = COALESCE(product_number, :product),
                        alias = CASE WHEN licensee_exists THEN NULL ELSE COALESCE(:alias, alias) END
                    WHERE source = :source AND number = :number
                    """).param("product", productNumber).param("alias", alias)
                    .param("source", source).param("number", number).update();
            final boolean named = productNumber != null && known.productNumber() == null;
            final boolean otherAlias = alias != null && !alias.equals(known.alias());
            if (!known.licenseeExists() && (named || otherAlias)) {
                tryAgainNow(source, number);
            }
            final Map<String, String> merged = new LinkedHashMap<>(known.properties());
            properties.forEach(merged::putIfAbsent);
            storeProperties(known, merged, known.setProperties());
        });
    }

    @Override
    public void setProperty(final String source, final String number, final String name, final String value) {
        transaction.executeWithoutResult(status -> {
            final Customer known = lockCustomer(source, number);
            final Map<String, String> merged = new LinkedHashMap<>(known.setProperties());
            merged.put(name, value);
            storeProperties(known, known.properties(), merged);
        });
    }

    @Override
    public boolean link(final String source, final String number, final String system, final String externalId) {
        return transaction.execute(status -> {
            lockCustomer(source, number);
            final String key = LINK + source + ":" + number + ":" + system;
            final String current = jdbc.sql("""
                    SELECT external_id FROM customer_link
                    WHERE source = :source AND customer_number = :number AND system = :system
                    """).param("source", source).param("number", number).param("system", system)
                    .query(String.class).optional().orElse(null);
            if (current != null) {
                jdbc.sql("""
                        DELETE FROM customer_link
                        WHERE source = :source AND customer_number = :number AND system = :system
                        """).param("source", source).param("number", number).param("system", system).update();
            }
            if (insertLink(source, number, system, externalId)) {
                resolve(key);
                return true;
            }
            if (current != null) {
                insertLink(source, number, system, current);
            }
            // without the id, which may be anything the source sent
            reportAnew(new Problem(key, "link", source, number, "link belongs to another customer"), true);
            return false;
        });
    }

    @Override
    public boolean claim(final String source, final String key, final String by) {
        return transaction.execute(status -> {
            jdbc.sql("INSERT INTO claim (source, claim_key, claimed_by) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                    .params(source, key, by).update();
            return jdbc.sql("SELECT claimed_by FROM claim WHERE source = ? AND claim_key = ?").params(source, key)
                    .query(String.class).single().equals(by);
        });
    }

    @Override
    public void grant(final GrantRequest request) {
        transaction.executeWithoutResult(status -> {
            lockGrant(request.source(), request.number());
            final boolean added = jdbc.sql("""
                    INSERT INTO license_grant (source, number, customer_number, product, template, properties, bought,
                        suffixed)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """).params(request.source(), request.number(), request.customer(), request.product(),
                            request.template(), json.writeValueAsString(request.properties()), request.bought(),
                            request.suffixed())
                    .update() == 1;
            if (!added && !isOfSameCustomer(request)) {
                return;
            }
            final boolean changed = added
                    // a grant without suffixes has one license number, so it can never have a second unit
                    || jdbc.sql("""
                            UPDATE license_grant SET bought = :bought, dirty = TRUE, next_attempt_at = NULL
                            WHERE source = :source AND number = :number AND bought < :bought AND suffixed
                            """).param("bought", request.bought()).param("source", request.source())
                            .param("number", request.number()).update() == 1;
            if (changed) {
                checkExcess(request.source(), request.number());
            }
        });
    }

    @Override
    public void revoke(final RevocationRequest request) {
        transaction.executeWithoutResult(status -> {
            final String reason = request.reason() == null ? "" : request.reason();
            lockGrant(request.source(), request.grantNumber());
            final boolean changed = jdbc.sql("""
                    INSERT INTO revocation (source, grant_number, product, reason, units, report, match_group,
                        event_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """).params(request.source(), request.grantNumber(), request.product(), reason, request.units(),
                            request.report().name(), request.matchGroup(), request.eventId())
                    .update() == 1
                    || raise(request.source(), request.grantNumber(), reason, request.units());
            if (changed && jdbc.sql("""
                    UPDATE license_grant SET dirty = TRUE, next_attempt_at = NULL WHERE source = ? AND number = ?
                    """).params(request.source(), request.grantNumber()).update() == 1) {
                checkExcess(request.source(), request.grantNumber());
            }
        });
    }

    // what the sync reads and records

    /** Grants to bring in line with NetLicensing: new ones, then those to be tried again; the oldest of each first. */
    public List<Grant> dueGrants(final Instant now, final int limit) {
        return jdbc.sql("""
                SELECT * FROM license_grant
                WHERE dirty AND (next_attempt_at IS NULL OR next_attempt_at <= :now)
                ORDER BY next_attempt_at NULLS FIRST, id LIMIT :limit
                """).param("now", utc(now)).param("limit", limit).query(this::readGrant).list();
    }

    /** Customers to bring in line with NetLicensing that no grant takes care of; in the same order. */
    public List<Customer> dueCustomers(final Instant now, final int limit) {
        return jdbc.sql("""
                SELECT * FROM customer c
                WHERE NOT synced AND (product_number IS NOT NULL OR set_properties <> '{}')
                    AND (next_attempt_at IS NULL OR next_attempt_at <= :now)
                    AND NOT EXISTS (SELECT 1 FROM license_grant g
                        WHERE g.source = c.source AND g.customer_number = c.number AND g.dirty)
                ORDER BY next_attempt_at NULLS FIRST, id LIMIT :limit
                """).param("now", utc(now)).param("limit", limit).query(this::readCustomer).list();
    }

    public Optional<Customer> findCustomer(final String source, final String number) {
        return jdbc.sql("SELECT * FROM customer WHERE source = ? AND number = ?").params(source, number)
                .query(this::readCustomer).optional();
    }

    /** From now on the customer's e-mail address is not stored. */
    public void licenseeExists(final Customer customer) {
        jdbc.sql("UPDATE customer SET licensee_exists = TRUE, alias = NULL WHERE source = ? AND number = ?")
                .params(customer.source(), customer.number()).update();
    }

    /** NetLicensing has the properties of this customer. Does nothing if they have changed since it was read. */
    public void customerSynced(final Customer customer) {
        jdbc.sql("""
                UPDATE customer SET synced = TRUE, attempts = 0, next_attempt_at = NULL, last_error = NULL
                WHERE source = ? AND number = ? AND properties = ? AND set_properties = ?
                """).params(customer.source(), customer.number(), json.writeValueAsString(customer.properties()),
                        json.writeValueAsString(customer.setProperties())).update();
    }

    /** @param error a reason code, never the message of an exception */
    public void customerFailed(final Customer customer, final String error, final Instant next) {
        jdbc.sql("""
                UPDATE customer SET attempts = attempts + 1, last_error = ?, next_attempt_at = ?
                WHERE source = ? AND number = ? AND NOT synced
                """).params(error, utc(next), customer.source(), customer.number()).update();
    }

    /** How many units the customer should have now, whatever the ledger said when the grant was read. */
    public int owed(final Grant grant) {
        return jdbc.sql(OWED).param("id", grant.id()).query(Integer.class).single();
    }

    public Map<Integer, UnitState> units(final Grant grant) {
        final Map<Integer, UnitState> units = new TreeMap<>();
        jdbc.sql("SELECT n, state FROM license_unit WHERE grant_id = ?").param(grant.id())
                .query(row -> {
                    units.put(row.getInt("n"), UnitState.valueOf(row.getString("state")));
                });
        return units;
    }

    /**
     * To be called before a license is created. If the answer to that is lost, NetLicensing may still create it, so the
     * grant stays due until then even if nothing is left to do, for example after a refund.
     */
    public void unitCreating(final Grant grant, final Instant until) {
        jdbc.sql("UPDATE license_grant SET creating_until = ? WHERE id = ?").params(utc(until), grant.id()).update();
    }

    public void unitCreated(final Grant grant, final int n) {
        transaction.executeWithoutResult(status -> {
            lockGrant(grant.source(), grant.number());
            createdForSure(grant);
            if (insertUnit(grant, n, UnitState.ACTIVE, null)) {
                dueAgain(grant);
                record(licenseChange("license.created", grant, n, null), grant.license(n));
            }
        });
    }

    /**
     * To be called before the license is deactivated. If the answer to that is lost, the unit still is not taken for
     * active.
     *
     * @return the reason; the same as before if the unit is being deactivated already
     */
    public String unitDeactivating(final Grant grant, final int n) {
        return transaction.execute(status -> {
            lockGrant(grant.source(), grant.number());
            if (jdbc.sql("""
                    UPDATE license_unit SET state = 'DEACTIVATING', reason = ?
                    WHERE grant_id = ? AND n = ? AND state = 'ACTIVE'
                    """).params(reasonFor(grant), grant.id(), n).update() == 1) {
                dueAgain(grant);
            }
            return jdbc.sql("SELECT reason FROM license_unit WHERE grant_id = ? AND n = ?").params(grant.id(), n)
                    .query(String.class).single();
        });
    }

    /** Does nothing if the unit is inactive already or was never created. */
    public void unitDeactivated(final Grant grant, final int n, final String reason) {
        transaction.executeWithoutResult(status -> {
            final String stored = reason == null ? "" : reason;
            lockGrant(grant.source(), grant.number());
            if (deactivateUnit(grant, n, stored)) {
                dueAgain(grant);
                record(licenseChange("license.deactivated", grant, n, stored.isEmpty() ? null : stored),
                        grant.license(n));
            }
        });
    }

    /**
     * NetLicensing says the license exists and is inactive. Its reason counts as a revocation, so that the unit is
     * neither replaced nor refunded twice. Nobody is told: it did not happen now.
     */
    public void unitFoundInactive(final Grant grant, final int n, final String reason) {
        transaction.executeWithoutResult(status -> {
            final String known = reason == null || reason.isBlank() ? "inactive" : reason;
            // units recorded at the same moment must see each other in the count below
            lockGrant(grant.source(), grant.number());
            createdForSure(grant);
            if (!insertUnit(grant, n, UnitState.INACTIVE, known) && !deactivateUnit(grant, n, known)) {
                return;
            }
            dueAgain(grant);
            final int inactive = jdbc.sql("""
                    SELECT COUNT(*) FROM license_unit WHERE grant_id = ? AND state <> 'ACTIVE' AND reason = ?
                    """).params(grant.id(), known).query(Integer.class).single();
            if (jdbc.sql("""
                    INSERT INTO revocation (source, grant_number, product, reason, units, report)
                    VALUES (?, ?, ?, ?, ?, 'NEVER') ON CONFLICT DO NOTHING
                    """).params(grant.source(), grant.number(), grant.product(), known, inactive).update() == 0) {
                raise(grant.source(), grant.number(), known, inactive);
            }
        });
    }

    /**
     * The revocation that the next unit is deactivated for; empty if it has no reason or there is none. Units that were
     * never created used up the earliest revocations, each unit deactivated so far used up a part of its own.
     */
    public String reasonFor(final Grant grant) {
        final List<Unused> revocations = jdbc.sql("""
                SELECT r.reason, r.units - (SELECT COUNT(*) FROM license_unit u
                    WHERE u.grant_id = :id AND u.state <> 'ACTIVE' AND u.reason = r.reason) AS unused
                FROM revocation r WHERE r.source = :source AND r.grant_number = :number ORDER BY r.id
                """).param("id", grant.id()).param("source", grant.source()).param("number", grant.number())
                .query((row, index) -> new Unused(row.getString("reason"), row.getObject("unused", Long.class)))
                .list();
        long neverCreated = jdbc.sql("""
                SELECT g.bought - (SELECT COUNT(*) FROM license_unit u WHERE u.grant_id = g.id)
                FROM license_grant g WHERE g.id = ?
                """).param(grant.id()).query(Long.class).single();
        for (final Unused revocation : revocations) {
            if (revocation.units() == null || revocation.units() > neverCreated) {
                return revocation.reason();
            }
            neverCreated -= Math.max(0, revocation.units());
        }
        return "";
    }

    /**
     * Nothing is left to do, unless a purchase, a revocation or a changed property came in meanwhile: then the grant
     * stays due. It also does while its customer is not marked as synced, so that has to happen first. While a license
     * may still appear, see {@link #unitCreating}, the grant is due again after a pause.
     */
    public void synced(final Grant grant, final Instant now) {
        transaction.executeWithoutResult(status -> {
            lockGrant(grant.source(), grant.number());
            // a changed property marks this row after the customer, so with the row locked the customer is up to date
            final int bought = jdbc.sql("SELECT bought FROM license_grant WHERE id = ? FOR UPDATE").param(grant.id())
                    .query(Integer.class).single();
            final boolean customerSynced = jdbc.sql("""
                    SELECT NOT EXISTS (SELECT 1 FROM customer c JOIN license_grant g
                        ON c.source = g.source AND c.number = g.customer_number WHERE g.id = ? AND NOT c.synced)
                    """).param(grant.id()).query(Boolean.class).single();
            final int owed = owed(grant);
            final Map<Integer, UnitState> units = units(grant);
            final long active = units.values().stream().filter(state -> state == UnitState.ACTIVE).count();
            final boolean done = customerSynced && !units.containsValue(UnitState.DEACTIVATING)
                    && (active == owed || active < owed && units.size() >= bought);
            jdbc.sql("""
                    UPDATE license_grant SET dirty = ?, attempts = 0, next_attempt_at = NULL, last_error = NULL
                    WHERE id = ?
                    """).params(!done, grant.id()).update();
            if (done) {
                jdbc.sql("""
                        UPDATE license_grant SET dirty = TRUE, next_attempt_at = ? WHERE id = ? AND creating_until > ?
                        """).params(utc(now.plus(LOOK_AGAIN)), grant.id(), utc(now)).update();
            }
        });
    }

    /** A part of what is to be done went well. The rest is due from now on, after grants that nobody has tried yet. */
    public void syncPaused(final Grant grant, final Instant now) {
        jdbc.sql("""
                UPDATE license_grant SET dirty = TRUE, attempts = 0, last_error = NULL, next_attempt_at = ?
                WHERE id = ?
                """).params(utc(now), grant.id()).update();
    }

    /** @param error a reason code, never the message of an exception */
    public void syncFailed(final Grant grant, final String error, final Instant next) {
        jdbc.sql("""
                UPDATE license_grant SET dirty = TRUE, attempts = attempts + 1, last_error = ?, next_attempt_at = ?
                WHERE id = ?
                """).params(error, utc(next), grant.id()).update();
    }

    // licenses the ledger does not know

    /** What to look up next for revocations without a purchase; in the same order as grants. */
    public Optional<Lookup> nextLookup(final Instant now) {
        return jdbc.sql("""
                SELECT r.source, r.grant_number,
                    (SELECT CASE WHEN MIN(o.product) = MAX(o.product) THEN MIN(o.product) END FROM revocation o
                        WHERE o.source = r.source AND o.grant_number = r.grant_number),
                    (SELECT MAX(o.attempts) FROM revocation o
                        WHERE o.source = r.source AND o.grant_number = r.grant_number)
                FROM revocation r
                WHERE NOT r.looked_up AND (r.next_attempt_at IS NULL OR r.next_attempt_at <= ?)
                    AND NOT EXISTS (SELECT 1 FROM license_grant g
                        WHERE g.source = r.source AND g.number = r.grant_number)
                ORDER BY r.next_attempt_at NULLS FIRST, r.id LIMIT 1
                """).param(utc(now))
                .query((row, index) -> new Lookup(row.getString(1), row.getString(2), row.getString(3),
                        row.getInt(4))).optional();
    }

    /** The sources of grants that this license number belongs to, whether or not the license was created yet. */
    public List<String> sourcesWithLicense(final String license) {
        final Matcher unit = SUFFIXED.matcher(license);
        final boolean suffixed = unit.matches();
        return jdbc.sql("""
                SELECT DISTINCT source FROM license_grant
                WHERE number = :license AND NOT suffixed OR number = :number AND suffixed AND bought >= :n
                """).param("license", license).param("number", suffixed ? unit.group(1) : "")
                .param("n", suffixed ? Integer.parseInt(unit.group(2)) : 0).query(String.class).list();
    }

    /** The lookup is complete. If nothing was taken over, the revocations now wait for their purchase. */
    public void lookedUp(final Lookup lookup) {
        jdbc.sql("""
                UPDATE revocation SET looked_up = TRUE, attempts = 0, next_attempt_at = NULL
                WHERE source = ? AND grant_number = ?
                """).params(lookup.source(), lookup.number()).update();
    }

    public void lookupFailed(final Lookup lookup, final Instant next) {
        jdbc.sql("""
                UPDATE revocation SET attempts = ?, next_attempt_at = ?
                WHERE source = ? AND grant_number = ? AND NOT looked_up
                """).params(lookup.attempts() + 1, utc(next), lookup.source(), lookup.number()).update();
    }

    /**
     * The lookup is complete: records the licenses as those of a grant whose purchase has yet to arrive. Nobody is told,
     * as nothing happened to them now.
     *
     * @param customer the licensee that has them
     * @param units all of them, from the first
     * @return false if the purchase has arrived meanwhile; then its sync finds them
     */
    public boolean adopt(final Lookup lookup, final String customer, final boolean suffixed,
            final List<FoundUnit> units) {
        return transaction.execute(status -> {
            lockGrant(lookup.source(), lookup.number());
            lookedUp(lookup);
            if (jdbc.sql("""
                    INSERT INTO license_grant (source, number, customer_number, product, bought, suffixed)
                    VALUES (:source, :number, :customer, (SELECT MIN(product) FROM revocation
                        WHERE source = :source AND grant_number = :number), :bought, :suffixed)
                    ON CONFLICT DO NOTHING
                    """).param("source", lookup.source()).param("number", lookup.number())
                    .param("customer", customer).param("bought", units.size()).param("suffixed", suffixed)
                    .update() == 0) {
                return false;
            }
            final Grant grant = findGrant(lookup.source(), lookup.number()).orElseThrow();
            for (int n = 1; n <= units.size(); n++) {
                final FoundUnit unit = units.get(n - 1);
                if (unit.active()) {
                    insertUnit(grant, n, UnitState.ACTIVE, null);
                } else {
                    unitFoundInactive(grant, n, unit.reason());
                }
            }
            checkExcess(grant.source(), grant.number());
            return true;
        });
    }

    // problems

    /**
     * For what the Gateway checks or tries again by itself. While the problem is known already, only its reason is kept
     * up to date. One that was dismissed stays quiet as long as it has the same reason; with another one it counts as
     * new.
     *
     * @param announce whether other systems hear about it
     */
    public void report(final Problem problem, final boolean announce) {
        transaction.executeWithoutResult(status -> {
            final Instant now = now();
            jdbc.sql("DELETE FROM problem WHERE problem_key = ? AND dismissed AND reason <> ?")
                    .params(problem.key(), problem.reason()).update();
            if (jdbc.sql("""
                    INSERT INTO problem (problem_key, kind, source, reference, reason, since)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """).params(problem.key(), problem.kind(), problem.source(), problem.reference(),
                            problem.reason(), utc(now)).update() == 0) {
                jdbc.sql("UPDATE problem SET reason = ? WHERE problem_key = ?")
                        .params(problem.reason(), problem.key()).update();
                return;
            }
            LOG.error("source={} kind={} reference={} reason={}", problem.source(), problem.kind(),
                    mask(problem.reference()), mask(problem.reason()));
            if (announce) {
                record(new Change(UUID.randomUUID().toString(), "attention.needed", 1, now, problem.source(), null,
                        null, null, null, null, problem.reason(), problem.reference()), null);
            }
        });
    }

    /**
     * The same for what an event has caused. Nothing repeats such a report by itself, so each one is about something
     * new, and a problem that was dismissed is reported anew even with the same reason.
     */
    public void reportAnew(final Problem problem, final boolean announce) {
        transaction.executeWithoutResult(status -> {
            jdbc.sql("DELETE FROM problem WHERE problem_key = ? AND dismissed").param(problem.key()).update();
            report(problem, announce);
        });
    }

    /** @return whether there was such a problem */
    public boolean resolve(final String problemKey) {
        return jdbc.sql("DELETE FROM problem WHERE problem_key = ?").param(problemKey).update() == 1;
    }

    /**
     * Reports revocations whose purchase has not arrived, as far as the mapping wants that, and resolves those whose
     * purchase has. Revocations of one group are one problem, and none if any of them has its purchase. Those not
     * looked up in NetLicensing yet are left out, and so is their group.
     */
    public void reportWaiting() {
        transaction.executeWithoutResult(status -> {
            final List<Problem> waiting = new ArrayList<>(jdbc.sql("""
                    SELECT DISTINCT r.source, r.grant_number FROM revocation r
                    WHERE r.report = 'ALWAYS' AND r.looked_up AND NOT EXISTS (SELECT 1 FROM license_grant g
                        WHERE g.source = r.source AND g.number = r.grant_number)
                    """).query((row, index) -> waiting("waiting:grant:", row.getString(1), row.getString(2),
                            row.getString(2))).list());
            waiting.addAll(jdbc.sql("""
                    SELECT r.source, r.match_group, MIN(r.event_id) FROM revocation r
                    LEFT JOIN license_grant g ON g.source = r.source AND g.number = r.grant_number
                    WHERE r.report = 'GROUP' GROUP BY r.source, r.match_group
                    HAVING COUNT(g.id) = 0 AND COUNT(CASE WHEN NOT r.looked_up THEN 1 END) = 0
                    """).query((row, index) -> waiting(WAITING_GROUP, row.getString(1), row.getString(2),
                            row.getString(3))).list());
            final Set<String> keys = waiting.stream().map(Problem::key).collect(Collectors.toSet());
            jdbc.sql("SELECT problem_key FROM problem WHERE kind = 'waiting'").query(String.class).list().stream()
                    .filter(key -> !keys.contains(key)).forEach(this::resolve);
            waiting.forEach(problem -> report(problem, false));
        });
    }

    private static Problem waiting(final String prefix, final String source, final String key,
            final String reference) {
        return new Problem(prefix + source + ":" + key, "waiting", source, reference,
                "purchase not found");
    }

    /** Those not dismissed, oldest first. */
    public List<Problem> problems() {
        return jdbc.sql("""
                SELECT problem_key, kind, source, reference, reason FROM problem
                WHERE NOT dismissed ORDER BY since, problem_key
                """).query((row, index) -> new Problem(row.getString(1), row.getString(2), row.getString(3),
                        row.getString(4), row.getString(5))).list();
    }

    /**
     * Those not dismissed that have this reference. The stored one is masked if it may be an address, and then the key
     * tells whether it is the one.
     */
    public List<Problem> problemsAbout(final String reference) {
        return problems().stream().filter(reference.indexOf('@') < 0
                ? problem -> reference.equals(problem.reference())
                : problem -> hasKeyAbout(problem, reference)).toList();
    }

    private static boolean hasKeyAbout(final Problem problem, final String reference) {
        final String key = problem.key();
        final String about = ":" + problem.source() + ":" + reference;
        if (key.startsWith(LINK)) {
            return key.startsWith(about + ":", key.indexOf(':'));
        }
        if (key.startsWith(WAITING_GROUP)) {
            // the group starts with the event id, as the mapping names it
            return key.startsWith(about + "@", WAITING_GROUP.length() - 1);
        }
        return key.endsWith(about);
    }

    /**
     * Stops reporting the problem until it is solved and comes back, its reason changes, or another event causes it,
     * see {@link #reportAnew}.
     *
     * @return false if it is gone, dismissed already, or has another reason by now, which nobody has seen
     */
    public boolean dismiss(final Problem problem) {
        return jdbc.sql("""
                UPDATE problem SET dismissed = TRUE WHERE problem_key = ? AND reason = ? AND NOT dismissed
                """).params(problem.key(), problem.reason()).update() == 1;
    }

    /** How many problems of each kind are not dismissed. */
    public Map<String, Integer> openProblemCounts() {
        final Map<String, Integer> counts = new TreeMap<>();
        jdbc.sql("SELECT kind, COUNT(*) FROM problem WHERE NOT dismissed GROUP BY kind").query(row -> {
            counts.put(row.getString(1), row.getInt(2));
        });
        return counts;
    }

    // what operators ask for

    /** Purchases. A failed one is one whose last sync failed, which is tried again. */
    public Counts counts() {
        return jdbc.sql("""
                SELECT COUNT(CASE WHEN dirty AND last_error IS NULL THEN 1 END),
                    COUNT(CASE WHEN dirty AND last_error IS NOT NULL THEN 1 END),
                    COUNT(CASE WHEN NOT dirty THEN 1 END)
                FROM license_grant
                """).query((row, index) -> new Counts(row.getInt(1), row.getInt(2), row.getInt(3))).single();
    }

    /** The purchase that waits for a sync, or for the next try, since the earliest event. */
    public Optional<GrantReport> oldestDue() {
        return jdbc.sql("""
                SELECT g.source, g.number FROM license_grant g
                JOIN event_grant e ON e.source = g.source AND e.grant_number = g.number
                WHERE g.dirty GROUP BY g.source, g.number ORDER BY MAX(e.event_row) LIMIT 1
                """).query(Named.class).optional().map(this::report);
    }

    /** What is known about a purchase number, or about the purchase that a license number belongs to. */
    public List<GrantReport> find(final String number) {
        final Matcher unit = SUFFIXED.matcher(number);
        final boolean suffixed = unit.matches();
        return jdbc.sql("""
                SELECT source, number FROM license_grant
                WHERE number = :number OR number = :purchase AND suffixed AND bought >= :n
                UNION SELECT source, grant_number FROM revocation WHERE grant_number = :number ORDER BY 1, 2
                """).param("number", number).param("purchase", suffixed ? unit.group(1) : "")
                .param("n", suffixed ? Integer.parseInt(unit.group(2)) : 0).query(Named.class).list().stream()
                .map(this::report).toList();
    }

    /** What is known about the purchases that an event has named, see {@link #forEvent}. */
    public List<GrantReport> ofEvent(final long eventRow) {
        return jdbc.sql("""
                SELECT source, grant_number AS number FROM event_grant WHERE event_row = ? ORDER BY source, grant_number
                """).param(eventRow).query(Named.class).list().stream().map(this::report).toList();
    }

    private GrantReport report(final Named purchase) {
        final List<Long> events = jdbc.sql("""
                SELECT event_row FROM event_grant WHERE source = ? AND grant_number = ? ORDER BY event_row DESC
                """).params(purchase.source(), purchase.number()).query(Long.class).list();
        final Optional<Grant> found = findGrant(purchase.source(), purchase.number());
        if (found.isEmpty()) {
            return new GrantReport(purchase.source(), purchase.number(), null, 0, null, Map.of(), events);
        }
        final Grant grant = found.get();
        final GrantReport.Sync sync = jdbc.sql("""
                SELECT dirty, next_attempt_at, last_error FROM license_grant WHERE id = ?
                """).param(grant.id()).query((row, index) -> {
                    final OffsetDateTime next = row.getObject("next_attempt_at", OffsetDateTime.class);
                    return new GrantReport.Sync(row.getBoolean("dirty"), row.getString("last_error"),
                            next == null ? null : next.toInstant());
                }).single();
        return new GrantReport(purchase.source(), purchase.number(), grant, owed(grant), sync, units(grant), events);
    }

    // parts of the above, always inside its transaction

    /** Creates the customer if needed, so that there is a row to lock. */
    private Customer lockCustomer(final String source, final String number) {
        jdbc.sql("INSERT INTO customer (source, number) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .params(source, number).update();
        return jdbc.sql("SELECT * FROM customer WHERE source = ? AND number = ? FOR UPDATE")
                .params(source, number).query(this::readCustomer).single();
    }

    /** Changed properties reach NetLicensing with the next sync of any grant, so the customer's grants become due. */
    private void storeProperties(final Customer known, final Map<String, String> properties,
            final Map<String, String> setProperties) {
        if (properties.equals(known.properties()) && setProperties.equals(known.setProperties())) {
            return;
        }
        jdbc.sql("""
                UPDATE customer SET properties = ?, set_properties = ?, synced = FALSE, next_attempt_at = NULL
                WHERE source = ? AND number = ?
                """).params(json.writeValueAsString(properties), json.writeValueAsString(setProperties),
                        known.source(), known.number()).update();
        jdbc.sql("""
                UPDATE license_grant SET dirty = TRUE, next_attempt_at = NULL
                WHERE source = ? AND customer_number = ?
                """).params(known.source(), known.number()).update();
    }

    /** What is now known may be what a failed sync of the customer, or of one of its grants, was waiting for. */
    private void tryAgainNow(final String source, final String number) {
        jdbc.sql("UPDATE customer SET next_attempt_at = NULL WHERE source = ? AND number = ?")
                .params(source, number).update();
        jdbc.sql("UPDATE license_grant SET next_attempt_at = NULL WHERE source = ? AND customer_number = ? AND dirty")
                .params(source, number).update();
    }

    private boolean insertLink(final String source, final String number, final String system,
            final String externalId) {
        return jdbc.sql("""
                INSERT INTO customer_link (source, customer_number, system, external_id)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """).params(source, number, system, externalId).update() == 1;
    }

    /** The larger number wins, so the order of events does not matter; null means all and is the largest. */
    private boolean raise(final String source, final String grantNumber, final String reason, final Integer units) {
        return jdbc.sql("""
                UPDATE revocation SET units = CAST(:units AS INTEGER)
                WHERE source = :source AND grant_number = :number AND reason = :reason
                    AND (units < CAST(:units AS INTEGER) OR units IS NOT NULL AND CAST(:units AS INTEGER) IS NULL)
                """).param("units", units).param("source", source).param("number", grantNumber)
                .param("reason", reason).update() == 1;
    }

    /**
     * Licenses cannot change hands, so a purchase of another customer under a known number gets none, and an operator
     * has to look at it. If the grant was taken over from NetLicensing, adds what only the purchase says.
     *
     * @return false if it is one of another customer; then nothing has changed
     */
    private boolean isOfSameCustomer(final GrantRequest request) {
        final Grant known = findGrant(request.source(), request.number()).orElseThrow();
        final String customer = known.customer();
        final Problem clash = new Problem("licensee:" + request.source() + ":" + request.number(), "sync",
                request.source(), request.number(), "license belongs to another licensee");
        if (customer != null && !customer.equals(request.customer())) {
            reportAnew(clash, true);
            return false;
        }
        if (known.template() != null) {
            return true;
        }
        resolve(clash.key());
        jdbc.sql("UPDATE license_grant SET customer_number = ?, product = ?, template = ?, properties = ? WHERE id = ?")
                .params(request.customer(), request.product(), request.template(),
                        json.writeValueAsString(request.properties()), known.id())
                .update();
        return true;
    }

    private Optional<Grant> findGrant(final String source, final String number) {
        return jdbc.sql("SELECT * FROM license_grant WHERE source = ? AND number = ?").params(source, number)
                .query(this::readGrant).optional();
    }

    /** Revocations of all units are left out: a chargeback after a refund is not a mistake. */
    private void checkExcess(final String source, final String number) {
        final Problem problem = new Problem("refund:" + source + ":" + number, "refund", source, number,
                "refund exceeds purchase");
        if (jdbc.sql("""
                SELECT g.bought < COALESCE((SELECT SUM(r.units) FROM revocation r
                    WHERE r.source = g.source AND r.grant_number = g.number), 0)
                FROM license_grant g WHERE g.source = ? AND g.number = ?
                """).params(source, number).query(Boolean.class).single()) {
            reportAnew(problem, false);
        } else {
            resolve(problem.key());
        }
    }

    /**
     * Makes purchases, revocations and the sync of one grant wait for each other, whether or not the grant exists yet.
     * Comes before any other lock of these, so that they cannot block each other.
     */
    private void lockGrant(final String source, final String number) {
        jdbc.sql("INSERT INTO grant_lock (source, grant_number) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .params(source, number).update();
        jdbc.sql("SELECT source FROM grant_lock WHERE source = ? AND grant_number = ? FOR UPDATE")
                .params(source, number).query(String.class).single();
    }

    /**
     * Whoever records what a call did may have lost the lease meanwhile, and another worker may have finished the grant
     * without knowing of it. Otherwise the grant is still due anyway, and {@link #synced} ends that.
     */
    private void dueAgain(final Grant grant) {
        jdbc.sql("UPDATE license_grant SET dirty = TRUE, next_attempt_at = NULL WHERE id = ?").param(grant.id())
                .update();
    }

    /**
     * Ends {@link #unitCreating}, also if another worker has recorded the unit. Units are created one after the other,
     * so there is no other one that could still appear.
     */
    private void createdForSure(final Grant grant) {
        jdbc.sql("UPDATE license_grant SET creating_until = NULL WHERE id = ?").param(grant.id()).update();
    }

    private boolean insertUnit(final Grant grant, final int n, final UnitState state, final String reason) {
        return jdbc.sql("""
                INSERT INTO license_unit (grant_id, n, state, reason) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """).params(grant.id(), n, state.name(), reason).update() == 1;
    }

    private boolean deactivateUnit(final Grant grant, final int n, final String reason) {
        return jdbc.sql("""
                UPDATE license_unit SET state = 'INACTIVE', reason = ?
                WHERE grant_id = ? AND n = ? AND state <> 'INACTIVE'
                """).params(reason, grant.id(), n).update() == 1;
    }

    private Change licenseChange(final String type, final Grant grant, final int n, final String reason) {
        final Map<String, String> customerIds = new TreeMap<>();
        jdbc.sql("SELECT system, external_id FROM customer_link WHERE source = ? AND customer_number = ?")
                .params(grant.source(), grant.customer()).query(row -> {
                    customerIds.put(row.getString(1), row.getString(2));
                });
        return new Change(UUID.randomUUID().toString(), type, 1, now(), grant.source(), grant.customer(),
                customerIds, grant.license(n), grant.product(), grant.template(), reason, null);
    }

    /** @param license the real number, which is masked in the change; it only orders the changes of one license */
    private void record(final Change change, final String license) {
        jdbc.sql("INSERT INTO change_log (id, type, license, fields, created_at) VALUES (?, ?, ?, ?, ?)")
                .params(change.id(), change.type(), license, json.writeValueAsString(change.toMap()),
                        utc(change.at()))
                .update();
    }

    private Grant readGrant(final ResultSet row, final int index) throws SQLException {
        return new Grant(row.getLong("id"), row.getString("source"), row.getString("number"),
                row.getString("customer_number"), row.getString("product"), row.getString("template"),
                texts(row.getString("properties")), row.getInt("bought"), row.getBoolean("suffixed"),
                row.getInt("attempts"));
    }

    private Customer readCustomer(final ResultSet row, final int index) throws SQLException {
        return new Customer(row.getString("source"), row.getString("number"), row.getString("product_number"),
                row.getString("alias"), texts(row.getString("properties")), texts(row.getString("set_properties")),
                row.getBoolean("licensee_exists"), row.getBoolean("synced"), row.getInt("attempts"));
    }

    private Map<String, String> texts(final String properties) {
        return json.readValue(properties, TEXTS);
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    /** A purchase number, whether or not the purchase has arrived. */
    private record Named(String source, String number) {
    }

    /** @param units how many units the revocation can still deactivate, null if any number */
    private record Unused(String reason, Long units) {
    }

    private final class EventWriter implements LedgerWriter {

        private final long eventRow;

        EventWriter(final long eventRow) {
            this.eventRow = eventRow;
        }

        @Override
        public void customer(final String source, final String productNumber, final String number,
                final String alias, final Map<String, String> properties) {
            Ledger.this.customer(source, productNumber, number, alias, properties);
        }

        @Override
        public void setProperty(final String source, final String number, final String name, final String value) {
            Ledger.this.setProperty(source, number, name, value);
        }

        @Override
        public boolean link(final String source, final String number, final String system, final String externalId) {
            return Ledger.this.link(source, number, system, externalId);
        }

        @Override
        public boolean claim(final String source, final String key, final String by) {
            return Ledger.this.claim(source, key, by);
        }

        @Override
        public void grant(final GrantRequest request) {
            transaction.executeWithoutResult(status -> {
                Ledger.this.grant(request);
                remember(request.source(), request.number());
            });
        }

        @Override
        public void revoke(final RevocationRequest request) {
            transaction.executeWithoutResult(status -> {
                Ledger.this.revoke(request);
                remember(request.source(), request.grantNumber());
            });
        }

        private void remember(final String source, final String grantNumber) {
            jdbc.sql("""
                    INSERT INTO event_grant (event_row, source, grant_number) VALUES (?, ?, ?) ON CONFLICT DO NOTHING
                    """).params(eventRow, source, grantNumber).update();
        }
    }
}

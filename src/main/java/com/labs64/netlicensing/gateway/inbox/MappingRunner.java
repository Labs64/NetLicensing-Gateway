package com.labs64.netlicensing.gateway.inbox;

import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.ledger.GrantRequest;
import com.labs64.netlicensing.gateway.ledger.LedgerWriter;
import com.labs64.netlicensing.gateway.ledger.RevocationRequest;
import com.labs64.netlicensing.gateway.ledger.RevocationRequest.Report;
import com.labs64.netlicensing.gateway.mapping.Expression;
import com.labs64.netlicensing.gateway.mapping.ExpressionException;
import com.labs64.netlicensing.gateway.mapping.OnMissing;
import com.labs64.netlicensing.gateway.mapping.Step;

/** Runs the steps a mapping declares for an event. They only write to the ledger; NetLicensing follows later. */
@Component
public class MappingRunner {

    private static final Logger LOG = LoggerFactory.getLogger(MappingRunner.class);
    private static final int MAX_UNITS = 1000;

    /** @throws EventFailedException if the event cannot be applied; what it has written has to be undone then */
    public void run(final SourceRuntime source, final Event event, final LedgerWriter ledger) {
        final String name = source.mapping().source();
        final Map<String, Object> variables = new HashMap<>();
        variables.put("event", event.raw());
        variables.put("config", source.config());
        final Run run = new Run(source, event, ledger);
        try {
            run.steps(source.mapping().on().getOrDefault(event.type(), List.of()), variables, Loop.NONE);
        } catch (final EventFailedException e) {
            throw e;
        } catch (final ExpressionException e) {
            throw new EventFailedException(e.getMessage());
        } catch (final DataIntegrityViolationException e) {
            // a value the database does not take
            throw new EventFailedException(e.getClass().getSimpleName());
        } catch (final DataAccessException e) {
            // a lock or an outage: the event is not to blame and can be applied later
            throw e;
        } catch (final RuntimeException e) {
            throw new EventFailedException(e.getClass().getSimpleName());
        }
        if (run.operations == 0) {
            // e.g. a charge for an already licensed period: make it findable when a buyer asks
            LOG.warn("source={} event={} type={} processed: nothing to do", name, mask(event.id()),
                    mask(event.type()));
        } else {
            LOG.info("source={} event={} type={} processed", name, mask(event.id()), mask(event.type()));
        }
    }

    /**
     * The loops around a step.
     *
     * @param matchGroup null outside of a loop with requireMatch
     * @param passes the index of the current pass of each loop
     */
    private record Loop(String matchGroup, String passes) {

        static final Loop NONE = new Loop(null, "");
    }

    /** The state of one event while its steps run. */
    private static final class Run {

        private final SourceRuntime source;
        private final String name;
        private final Event event;
        private final LedgerWriter ledger;
        private final Set<String> grants = new HashSet<>();
        private final Set<String> licenses = new HashSet<>();
        /** Number and reason of each deactivation so far, and whether it named units. */
        private final Map<List<String>, Boolean> deactivated = new HashMap<>();
        private int operations;
        private int revocations;

        Run(final SourceRuntime source, final Event event, final LedgerWriter ledger) {
            this.source = source;
            this.name = source.mapping().source();
            this.event = event;
            this.ledger = ledger;
        }

        void steps(final List<Step> steps, final Map<String, Object> variables, final Loop loop) {
            for (final Step step : steps) {
                if (step.when() == null || Boolean.TRUE.equals(step.when().eval(variables))) {
                    run(step, variables, loop);
                } else if (step instanceof Step.Claim claim) {
                    // later steps can use the name all the same
                    variables.put(claim.as(), false);
                }
            }
        }

        private void run(final Step step, final Map<String, Object> variables, final Loop loop) {
            switch (step) {
                case Step.ForEach forEach -> forEach(forEach, variables, loop);
                case Step.Claim claim -> claim(claim, variables);
                case Step.EnsureLicensee ensure -> ensure(ensure, variables);
                case Step.SetLicenseeProperty set -> {
                    final String number = text(set.number(), variables);
                    ledger.setProperty(name, number, text(set.name(), variables), text(set.value(), variables));
                    done("licensee.setProperty", number);
                }
                case Step.LinkLicensee link -> {
                    final String number = text(link.number(), variables);
                    // an id that belongs to another customer is reported by the ledger and holds nothing back
                    ledger.link(name, number, text(link.system(), variables), text(link.id(), variables));
                    done("licensee.link", number);
                }
                case Step.CreateLicense create -> create(create, variables);
                case Step.DeactivateLicense deactivate -> deactivate(deactivate, variables, loop.matchGroup());
            }
        }

        /** A lost claim usually means that there is no license, so it has to be findable when a buyer asks. */
        private void claim(final Step.Claim step, final Map<String, Object> variables) {
            final boolean mine = ledger.claim(name, text(step.key(), variables), text(step.by(), variables));
            variables.put(step.as(), mine);
            if (!mine) {
                // without the key, which may be anything the source sent
                LOG.warn("source={} event={} type={} already claimed by another: {}", name, mask(event.id()),
                        mask(event.type()), step.key().location());
            }
        }

        private void forEach(final Step.ForEach step, final Map<String, Object> variables, final Loop outer) {
            if (!(step.items().eval(variables) instanceof List<?> items)) {
                throw new EventFailedException("not a list at " + step.items().location());
            }
            final String matchGroup = step.requireMatch()
                    ? event.id() + "@" + step.items().location() + outer.passes()
                    : outer.matchGroup();
            final int before = revocations;
            int pass = 0;
            for (final Object item : items) {
                final Map<String, Object> inner = new HashMap<>(variables);
                inner.put(step.as(), item);
                steps(step.steps(), inner, new Loop(matchGroup, outer.passes() + "#" + pass++));
            }
            if (step.requireMatch() && revocations == before) {
                throw new EventFailedException("nothing to deactivate at " + step.items().location());
            }
        }

        private void ensure(final Step.EnsureLicensee step, final Map<String, Object> variables) {
            final String number = text(step.number(), variables);
            final String alias = step.alias() != null && step.alias().eval(variables) instanceof String value
                    && !value.isBlank() ? value : null;
            ledger.customer(name, source.productNumber(), number, alias, properties(step.properties(), variables));
            done("licensee.ensure", number);
        }

        private void create(final Step.CreateLicense step, final Map<String, Object> variables) {
            final String product = text(step.product(), variables);
            if (source.ignoredProducts().contains(product)) {
                return;
            }
            final String template = source.products().get(product);
            if (template == null) {
                throw new EventFailedException("unmapped product " + mask(product));
            }
            final String licensee = text(step.licensee(), variables);
            final String number = text(step.number(), variables);
            final boolean suffixed = step.quantity() != null;
            final int bought = suffixed ? quantity(step.quantity().eval(variables)) : 1;
            requireNew(number, bought, suffixed);
            ledger.grant(new GrantRequest(name, number, licensee, product, template,
                    properties(step.properties(), variables), bought, suffixed));
            done("license.create", number);
        }

        /** The ledger takes a second grant with the same number for the same purchase, so units would be lost. */
        private void requireNew(final String number, final int bought, final boolean suffixed) {
            boolean unused = grants.add(number);
            for (int unit = 1; unit <= bought; unit++) {
                unused &= licenses.add(suffixed ? number + "-" + unit : number);
            }
            if (!unused) {
                throw new EventFailedException("the same license number appears twice in one event");
            }
        }

        private void deactivate(final Step.DeactivateLicense step, final Map<String, Object> variables,
                final String matchGroup) {
            final String product = step.product() == null ? null : text(step.product(), variables);
            if (product != null && source.ignoredProducts().contains(product)) {
                return;
            }
            final String number = text(step.number(), variables);
            final String reason = step.reason() == null ? null : text(step.reason(), variables);
            final Integer units = units(step, variables);
            requireNew(number, reason, units);
            ledger.revoke(new RevocationRequest(name, number, product, reason, units, report(step, matchGroup),
                    matchGroup, event.id()));
            revocations++;
            done("license.deactivate", number);
        }

        /** The ledger keeps only the larger count of the same number and reason, so units would stay active. */
        private void requireNew(final String number, final String reason, final Integer units) {
            final Boolean counted = deactivated.put(List.of(number, reason == null ? "" : reason), units != null);
            if (counted != null && (counted || units != null)) {
                throw new EventFailedException("the same license number is deactivated twice with units in one event");
            }
        }

        /** @return null for all */
        private static Integer units(final Step.DeactivateLicense step, final Map<String, Object> variables) {
            final Object units = step.units() == null ? "all" : step.units().eval(variables);
            return "all".equals(units) ? null : Integer.valueOf(quantity(units));
        }

        private static Report report(final Step.DeactivateLicense step, final String matchGroup) {
            if (matchGroup != null) {
                return Report.GROUP;
            }
            return step.onMissing() == OnMissing.FAIL ? Report.ALWAYS : Report.NEVER;
        }

        private void done(final String operation, final String number) {
            operations++;
            LOG.info("source={} event={} {} number={}", name, mask(event.id()), operation, mask(number));
        }

        private static Map<String, String> properties(final Map<String, Expression> expressions,
                final Map<String, Object> variables) {
            final Map<String, String> properties = new LinkedHashMap<>();
            expressions.forEach((key, value) -> properties.put(key, text(value, variables)));
            return properties;
        }

        private static String text(final Expression expression, final Map<String, Object> variables) {
            final Object value = expression.eval(variables);
            if ((value instanceof String || value instanceof Long || value instanceof Boolean)
                    && !value.toString().isBlank()) {
                return value.toString();
            }
            throw new EventFailedException("no usable value at " + expression.location());
        }

        private static int quantity(final Object value) {
            try {
                final int quantity = new BigDecimal(String.valueOf(value).strip()).intValueExact();
                if (quantity >= 1 && quantity <= MAX_UNITS) {
                    return quantity;
                }
            } catch (final NumberFormatException | ArithmeticException e) {
                // reported below, without the value
            }
            throw new EventFailedException("quantity must be a whole number from 1 to " + MAX_UNITS);
        }
    }
}

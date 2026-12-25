package com.labs64.netlicensing.gateway.engine;

import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.CreateResult;
import com.labs64.netlicensing.gateway.licensing.LicenseState;
import com.labs64.netlicensing.gateway.licensing.Licensing;
import com.labs64.netlicensing.gateway.licensing.LicensingException;
import com.labs64.netlicensing.gateway.mapping.Expression;
import com.labs64.netlicensing.gateway.mapping.ExpressionException;
import com.labs64.netlicensing.gateway.mapping.OnMissing;
import com.labs64.netlicensing.gateway.mapping.Step;

import tools.jackson.databind.json.JsonMapper;

/** Runs the steps a mapping declares for an event. Stores nothing itself. */
@Component
public class MappingEngine {

    private static final Logger LOG = LoggerFactory.getLogger(MappingEngine.class);
    private static final int MAX_UNITS = 1000;

    private final JsonMapper json = JsonMapper.builder().build();

    /**
     * Picking the units to deactivate is read-then-write, so two refunds of one order must not run at once. This only
     * covers one instance of the gateway.
     */
    private final Lock[] deactivationLocks = Stream.generate(ReentrantLock::new).limit(64).toArray(Lock[]::new);

    public void process(final SourceRuntime source, final Event event, final Licensing licensing) {
        final String name = source.mapping().source();
        final List<Step> steps = source.mapping().on().get(event.type());
        if (steps == null) {
            LOG.info("source={} event={} type={} ignored: no rule", name, mask(event.id()), mask(event.type()));
            return;
        }
        final Map<String, Object> variables = new HashMap<>();
        variables.put("event", event.raw());
        variables.put("config", source.config());
        try {
            final Run run = new Run(source, event, licensing);
            run.steps(steps, variables);
            if (run.operations == 0) {
                // e.g. a charge for an already licensed period: make it findable when a buyer asks
                LOG.warn("source={} event={} type={} processed: nothing to do", name, mask(event.id()),
                        mask(event.type()));
                return;
            }
        } catch (final EventFailedException e) {
            throw e;
        } catch (final ExpressionException | LicensingException e) {
            throw new EventFailedException(e.getMessage());
        } catch (final RuntimeException e) {
            throw new EventFailedException(e.getClass().getSimpleName());
        }
        LOG.info("source={} event={} type={} processed", name, mask(event.id()), mask(event.type()));
    }

    /** The state of one event while its steps run. */
    private final class Run {

        private final SourceRuntime source;
        private final Event event;
        private final Licensing licensing;
        private final Account account;
        private final Set<String> created = new HashSet<>();
        private int matches;
        private int operations;

        Run(final SourceRuntime source, final Event event, final Licensing licensing) {
            this.source = source;
            this.event = event;
            this.licensing = licensing;
            this.account = source.account();
        }

        void steps(final List<Step> steps, final Map<String, Object> variables) {
            for (final Step step : steps) {
                if (step.when() != null && !Boolean.TRUE.equals(step.when().eval(variables))) {
                    continue;
                }
                switch (step) {
                    case Step.ForEach forEach -> forEach(forEach, variables);
                    case Step.ReadLicensee read -> variables.put(read.as(), licensing
                            .findLicensee(account, text(read.number(), variables))
                            .orElseThrow(() -> new EventFailedException("licensee not found")).properties());
                    case Step.EnsureLicensee ensure -> ensure(ensure, variables);
                    case Step.SetLicenseeProperty set -> {
                        final String number = text(set.number(), variables);
                        licensing.setLicenseeProperty(account, number, text(set.name(), variables),
                                text(set.value(), variables));
                        done("licensee.setProperty", number, "updated");
                    }
                    case Step.CreateLicense create -> create(create, variables);
                    case Step.DeactivateLicense deactivate -> deactivate(deactivate, variables);
                }
            }
        }

        private void forEach(final Step.ForEach step, final Map<String, Object> variables) {
            if (!(step.items().eval(variables) instanceof List<?> items)) {
                throw new EventFailedException("not a list at " + step.items().location());
            }
            final int before = matches;
            for (final Object item : items) {
                final Map<String, Object> inner = new HashMap<>(variables);
                inner.put(step.as(), item);
                steps(step.steps(), inner);
            }
            if (step.requireMatch() && matches == before) {
                throw new EventFailedException("nothing to deactivate");
            }
        }

        private void ensure(final Step.EnsureLicensee step, final Map<String, Object> variables) {
            final String number = text(step.number(), variables);
            if (licensing.findLicensee(account, number).isPresent()) {
                done("licensee.ensure", number, "exists");
                return;
            }
            final Map<String, String> properties = properties(step.properties(), variables);
            if (step.alias() != null && step.alias().eval(variables) instanceof String alias && !alias.isBlank()) {
                properties.put("aliases", json.writeValueAsString(List.of(alias)));
            }
            final CreateResult result = licensing.createLicensee(account, source.productNumber(), number, properties);
            if (result == CreateResult.EXISTS && licensing.findLicensee(account, number).isEmpty()) {
                throw new EventFailedException("alias already belongs to another licensee");
            }
            done("licensee.ensure", number, result.name());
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
            final List<String> numbers = new ArrayList<>();
            if (step.quantity() == null) {
                numbers.add(number);
            } else {
                final int quantity = quantity(step.quantity().eval(variables));
                for (int unit = 1; unit <= quantity; unit++) {
                    numbers.add(number + "-" + unit);
                }
            }
            if (numbers.stream().anyMatch(n -> !created.add(n))) {
                throw new EventFailedException("the same license number appears twice in one event");
            }
            final Map<String, String> properties = properties(step.properties(), variables);
            if (licensing.isTimeVolume(account, template)) {
                properties.put("startDate", "now");
            }
            for (final String unit : numbers) {
                final CreateResult result = licensing.createLicense(account, licensee, template, unit,
                        new LinkedHashMap<>(properties));
                done("license.create", unit, result.name());
            }
        }

        private void deactivate(final Step.DeactivateLicense step, final Map<String, Object> variables) {
            if (step.product() != null && source.ignoredProducts().contains(text(step.product(), variables))) {
                return;
            }
            final String number = text(step.number(), variables);
            final Lock lock = deactivationLocks[Math.floorMod((account.apiKey() + '/' + number).hashCode(),
                    deactivationLocks.length)];
            lock.lock();
            try {
                deactivate(step, number, variables);
            } finally {
                lock.unlock();
            }
        }

        private void deactivate(final Step.DeactivateLicense step, final String number,
                final Map<String, Object> variables) {
            final String reason = step.reason() == null ? null : text(step.reason(), variables);
            if (step.units() == null) {
                final LicenseState license = licensing.findLicense(account, number).orElse(null);
                if (license == null) {
                    missing(step);
                    return;
                }
                matches++;
                if (license.active()) {
                    deactivate(number, reason);
                }
                return;
            }
            final List<LicenseState> units = new ArrayList<>();
            while (units.size() <= MAX_UNITS) {
                final LicenseState unit = licensing.findLicense(account, number + "-" + (units.size() + 1))
                        .orElse(null);
                if (unit == null) {
                    break;
                }
                units.add(unit);
            }
            if (units.isEmpty()) {
                missing(step);
                return;
            }
            matches++;
            final Object wanted = step.units().eval(variables);
            int remaining = units.size();
            if (!"all".equals(wanted)) {
                final int quantity = quantity(wanted);
                if (units.size() < quantity) {
                    throw new EventFailedException("fewer licenses exist than are to be deactivated");
                }
                // units already deactivated for this reason make a repeated event harmless
                remaining = quantity - (int) units.stream()
                        .filter(u -> !u.active() && reason.equals(u.deactivatedBy())).count();
            }
            for (int unit = units.size(); unit >= 1 && remaining > 0; unit--) {
                if (units.get(unit - 1).active()) {
                    deactivate(number + "-" + unit, reason);
                    remaining--;
                }
            }
        }

        private void deactivate(final String number, final String reason) {
            licensing.deactivateLicense(account, number, reason);
            done("license.deactivate", number, "deactivated");
        }

        private void missing(final Step.DeactivateLicense step) {
            if (step.onMissing() == OnMissing.FAIL) {
                throw new EventFailedException("nothing to deactivate");
            }
        }

        private void done(final String operation, final String number, final String outcome) {
            operations++;
            LOG.info("source={} event={} {} number={} outcome={}", source.mapping().source(), mask(event.id()),
                    operation, mask(number), outcome);
        }

        private Map<String, String> properties(final Map<String, Expression> expressions,
                final Map<String, Object> variables) {
            final Map<String, String> properties = new LinkedHashMap<>();
            expressions.forEach((key, value) -> properties.put(key, text(value, variables)));
            return properties;
        }

        private String text(final Expression expression, final Map<String, Object> variables) {
            final Object value = expression.eval(variables);
            if ((value instanceof String || value instanceof Long || value instanceof Boolean)
                    && !value.toString().isBlank()) {
                return value.toString();
            }
            throw new EventFailedException("no usable value at " + expression.location());
        }

        private int quantity(final Object value) {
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

package com.labs64.netlicensing.gateway.mapping;

import java.util.List;
import java.util.Map;

/** One operation of a mapping. {@code when} is null for unconditional steps. */
public sealed interface Step {

    Expression when();

    record ForEach(Expression when, Expression items, String as, List<Step> steps, boolean requireMatch)
            implements Step {
    }

    record ReadLicensee(Expression when, Expression number, String as) implements Step {
    }

    record EnsureLicensee(Expression when, Expression number, Expression alias, Map<String, Expression> properties)
            implements Step {
    }

    record SetLicenseeProperty(Expression when, Expression number, Expression name, Expression value)
            implements Step {
    }

    record CreateLicense(Expression when, Expression licensee, Expression number, Expression product,
            Expression quantity, Map<String, Expression> properties) implements Step {
    }

    record DeactivateLicense(Expression when, Expression number, Expression product, Expression units,
            Expression reason, OnMissing onMissing) implements Step {
    }
}

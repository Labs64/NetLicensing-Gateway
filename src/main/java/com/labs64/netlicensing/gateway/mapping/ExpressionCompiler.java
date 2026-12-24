package com.labs64.netlicensing.gateway.mapping;

import java.util.Set;

import dev.cel.bundle.Cel;
import dev.cel.bundle.CelBuilder;
import dev.cel.bundle.CelFactory;
import dev.cel.common.types.SimpleType;
import dev.cel.common.CelValidationException;
import dev.cel.parser.CelStandardMacro;
import dev.cel.runtime.CelEvaluationException;

/** Compiles CEL expressions against the variables in scope. */
public final class ExpressionCompiler {

    private ExpressionCompiler() {
    }

    public static Expression compile(final String source, final Set<String> variables, final String location) {
        final CelBuilder builder = CelFactory.standardCelBuilder()
                .setStandardMacros(CelStandardMacro.STANDARD_MACROS);
        variables.forEach(name -> builder.addVar(name, SimpleType.DYN));
        final Cel cel = builder.build();
        try {
            return new Expression(location, cel.createProgram(cel.compile(source).getAst()));
        } catch (final CelValidationException | CelEvaluationException e) {
            throw new MappingException(location + ": invalid expression: " + e.getMessage());
        }
    }
}

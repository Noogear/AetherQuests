package com.aether.quests.api;

import com.aether.advancement.config.ValidationDiagnostic;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public record ValidationReport(List<ValidationDiagnostic> errors, List<String> warnings) {
    public static final ValidationReport EMPTY = new ValidationReport(List.of(), List.of());

    public ValidationReport {
        errors = errors == null ? List.of() : List.copyOf(errors);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public boolean ok() {
        return errors.isEmpty();
    }

    public boolean hasWarnings() {
        return !warnings.isEmpty();
    }

    public ValidationReport merge(ValidationReport other) {
        if (other == null || (other.errors.isEmpty() && other.warnings.isEmpty())) return this;
        if (this.errors.isEmpty() && this.warnings.isEmpty()) return other;
        var mergedErrors = new ArrayList<ValidationDiagnostic>(this.errors.size() + other.errors.size());
        mergedErrors.addAll(this.errors);
        mergedErrors.addAll(other.errors);
        var mergedWarnings = new ArrayList<String>(this.warnings.size() + other.warnings.size());
        mergedWarnings.addAll(this.warnings);
        mergedWarnings.addAll(other.warnings);
        return new ValidationReport(mergedErrors, mergedWarnings);
    }

    public static ValidationReport merge(Collection<ValidationReport> reports) {
        if (reports == null || reports.isEmpty()) return EMPTY;
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();
        for (var report : reports) {
            if (report == null) continue;
            errors.addAll(report.errors());
            warnings.addAll(report.warnings());
        }
        return errors.isEmpty() && warnings.isEmpty() ? EMPTY : new ValidationReport(errors, warnings);
    }

    public String formatSummary() {
        if (errors.isEmpty() && warnings.isEmpty()) {
            return "OK (0 errors, 0 warnings)";
        }
        var sb = new StringBuilder();
        sb.append(ok() ? "OK" : "FAILED")
                .append(" (").append(errors.size()).append(" error(s), ")
                .append(warnings.size()).append(" warning(s))");
        for (var error : errors) {
            sb.append('\n').append("  ").append(error.format());
        }
        for (var warning : warnings) {
            sb.append('\n').append("  [WARN] ").append(warning);
        }
        return sb.toString();
    }
}

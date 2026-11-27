package com.worknai.mobilepay;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

class ArchitectureTests {
    @Test
    void financialModulesKeepTheirDependencyDirection() {
        var code = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.worknai.mobilepay");
        noClasses().that().resideInAPackage("..modules.ledger..").should().dependOnClassesThat()
                .resideInAnyPackage("..modules.payments..", "..modules.wallet..", "..modules.reconciliation..")
                .check(code);
        noClasses().that().resideInAPackage("..modules.wallet..").should().dependOnClassesThat()
                .resideInAnyPackage("..modules.payments..", "..modules.reconciliation..", "..modules.providers..")
                .check(code);
        noClasses().that().resideInAPackage("..modules.payments.domain..").should().dependOnClassesThat()
                .resideInAnyPackage("org.springframework..", "..modules.payments.infrastructure..", "..modules.providers.payonclick..")
                .check(code);
        noClasses().that().resideInAPackage("..modules.payments.application..").should().dependOnClassesThat()
                .resideInAPackage("..modules.providers.payonclick..")
                .check(code);
    }
}

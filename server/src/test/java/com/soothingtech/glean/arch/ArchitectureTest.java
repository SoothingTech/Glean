package com.soothingtech.glean.arch;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 架构门禁：把 docs/概要设计-初稿.md 5.2.3 与 docs/5.7.3 5.7.3.8 的硬约束
 * 变成构建期可执行的规则。违反即构建失败，不再依赖人肉评审。
 *
 * <p>规则只断言<b>当前代码已满足</b>的方向，避免一上线就红：
 * <ul>
 *   <li>common / account 是基座，不得依赖业务模块</li>
 *   <li>业务模块单向：ingest 不依赖 task/view；task 不依赖 view</li>
 *   <li>视图聚合只读：不得依赖仓储、JPA 或 Spring Data</li>
 * </ul>
 */
@AnalyzeClasses(packages = "com.soothingtech.glean", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String[] BUSINESS_MODULES = {"..task..", "..ingest..", "..view.."};

    @ArchTest
    static final ArchRule common_is_independent_of_business_modules =
            noClasses().that().resideInAPackage("..common..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..account..", "..task..", "..ingest..", "..view..")
                    .because("common 是公共基座，不得反向依赖任何业务模块（5.2.3 第 3 条）");

    @ArchTest
    static final ArchRule account_is_independent_of_business_modules =
            noClasses().that().resideInAPackage("..account..")
                    .should().dependOnClassesThat().resideInAnyPackage(BUSINESS_MODULES)
                    .because("账号与授权被所有模块依赖，不反向依赖业务（5.2.3 第 3 条）");

    @ArchTest
    static final ArchRule ingest_does_not_depend_on_task_or_view =
            noClasses().that().resideInAPackage("..ingest..")
                    .should().dependOnClassesThat().resideInAnyPackage("..task..", "..view..")
                    .because("采集接入只能通过领域事件通知下游，不得直接调用任务中心或视图（5.2.3 第 1 条）");

    @ArchTest
    static final ArchRule task_does_not_depend_on_view =
            noClasses().that().resideInAPackage("..task..")
                    .should().dependOnClassesThat().resideInAnyPackage("..view..")
                    .because("视图只读下游，业务模块不得依赖它（5.2.3 第 2 条）");

    @ArchTest
    static final ArchRule view_is_read_only =
            noClasses().that().resideInAPackage("..view..")
                    .should().dependOnClassesThat().haveSimpleNameEndingWith("Repository")
                    .orShould().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework.data..", "jakarta.persistence..", "javax.sql..")
                    .because("视图聚合只读，不得触碰仓储与持久化 API（5.2.3 第 2 条、5.7.3.8）")
                    .allowEmptyShould(true);   // view 模块尚未合入时规则为空，不判失败
}

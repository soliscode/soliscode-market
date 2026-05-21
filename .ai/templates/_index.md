# Design Templates

Reusable templates for designing and implementing a software system. Templates are organized in three sections:

- **`system/`** — Tech-neutral: architecture, domain model, contracts, features, and decisions independent of any language or framework
- **`tech/`** — Tech-aware: language-specific conventions, module designs, cross-cutting concerns, and implementation-level feature design
- **`plan/`** — Implementation planning: build order, task breakdowns, progress tracking, and post-implementation change management

## Structure

```
templates/
  system/
    context-and-scope.md
    goals-and-constraints.md
    quality-requirements.md
    solution-strategy.md
    building-block-view.md
    runtime-view.md
    deployment-view.md
    domain-model.md
    api-contracts.md
    observability.md
    security.md
    glossary.md
    risks.md
    synthesis.md
    changelog.md
    decisions/
      decision-record.md
    components/
      component-overview.md
      component-domain-model.md
    features/
      _feature-template/
        requirements.md
        design.md

  tech/
    reference/
      tech-stack.md
      tech-decisions.md
      coding-conventions.md
      project-layout.md
      build-and-ci.md
      dependency-management.md
    modules/
      module-design.md
      module-test-design.md
    cross-cutting/
      concurrency.md
      serialization.md
      error-model.md
      assembly-and-config.md
      observability.md
      persistence.md
      security.md
      test-infrastructure.md
    interface-catalog.md
    traceability.md
    synthesis.md
    changelog.md
    features/
      _feature-template/
        implementation.md
        test-design.md

  plan/
    initial/
      implementation-order.md
      progress.md
      features/
        _feature-template/
          tasks.md
          progress.md
    changes/
      _change-template/
        summary.md
        tasks.md
        progress.md
```

## Workflow

### Phase 1: System Design (Iterative)

System design agents guide the human designer through the `system/` templates. Work proceeds incrementally — a feature's requirements and design can be completed before moving to the next. The system design is internally validated using `system/synthesis.md`.

1. Start with top-level system templates: context, goals, quality requirements, solution strategy
2. Define the building block view, runtime view, and deployment view
3. Capture the domain model, API contracts, and cross-cutting concerns (observability, security)
4. Create numbered feature directories from `system/features/_feature-template/` (e.g., `001-user-auth/`)
5. Record architectural decisions in `system/decisions/`
6. Use `system/synthesis.md` for internal consistency checks

### Phase 2: Implementation Design (Iterative)

Tech design agents transform the system design into tech-aware implementation design. The human makes technology-specific decisions via `tech/reference/tech-decisions.md`. Work can proceed feature-by-feature alongside phase 1.

1. Establish reference documents: tech stack, tech decisions, coding conventions, project layout, build setup, dependency management
2. Define cross-cutting concerns: concurrency, serialization, error model, assembly, observability, persistence, security, test infrastructure
3. Create module designs and test designs
4. Create implementation-level feature directories from `tech/features/_feature-template/`
5. Build the interface catalog for cross-module contracts
6. Verify coverage using `tech/traceability.md` and consistency using `tech/synthesis.md`

### Phase 3: Implementation (Planned)

Implementation agents use the tech design to generate code. Work follows the plan.

1. Fill in `plan/initial/implementation-order.md` to define the build sequence
2. Create `plan/initial/features/NNN-name/` folders with task breakdowns
3. Generate code in the order specified, tracking progress per feature
4. Roll up progress to `plan/initial/progress.md`

### Post-Implementation Changes

When design changes occur after initial implementation:

1. Modify the relevant `system/` and `tech/` documents in place
2. Record the change in `system/changelog.md` and/or `tech/changelog.md`
3. Create `plan/changes/NNN-change-name/` with summary, tasks, and progress
4. Implement the change following the task breakdown

# {Project Name} — Assembly and Configuration

> Application wiring, dependency injection, configuration loading, and lifecycle.

---

## 1. Application Entry Point

| Class | Module | Responsibility |
|-------|--------|---------------|
| {MainClass} | {module-app} | {Bootstraps the application, wires dependencies} |

## 2. Dependency Injection

<!-- How components are wired together. -->

| Component | Injected Dependencies | Configured By |
|-----------|----------------------|---------------|
| {Component} | {What it receives} | {Config property or profile} |

## 3. Configuration Schema

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| {property.key} | {type} | {default} | {what it controls} |

## 4. Profiles / Modes

| Profile | Purpose | Key Differences |
|---------|---------|----------------|
| {e.g., dev} | {Development} | {In-memory transport, text codec} |
| {e.g., prod} | {Production} | {Binary transport, persistence enabled} |

## 5. Startup Sequence

1. {Step 1, e.g., "Load configuration"}
2. {Step 2, e.g., "Initialize transport layer"}
3. {Step 3, e.g., "Start matching threads"}
4. {Step 4, e.g., "Open FIX listener"}

## 6. Shutdown Sequence

1. {Step 1, e.g., "Stop accepting new connections"}
2. {Step 2, e.g., "Drain in-flight orders"}
3. {Step 3, e.g., "Flush logs and metrics"}
4. {Step 4, e.g., "Close transports"}

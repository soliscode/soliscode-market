Run the test suite from the `market/` directory.

If `$ARGUMENTS` is provided, run only that test class or method:

```bash
# Specific test: /test MyClassTest or /test MyClassTest#myMethod
cd market && mvn test -Dtest="$ARGUMENTS"
```

If no arguments, run all tests:

```bash
cd market && mvn test
```

Report any failures with the test name, expected vs. actual values, and the relevant stack trace lines.

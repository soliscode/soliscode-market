Run the application from the `market/` directory:

```bash
cd market && mvn compile exec:java -Dexec.mainClass="com.soliscode.Main"
```

If `$ARGUMENTS` is provided, pass it as program arguments:

```bash
cd market && mvn compile exec:java -Dexec.mainClass="com.soliscode.Main" -Dexec.args="$ARGUMENTS"

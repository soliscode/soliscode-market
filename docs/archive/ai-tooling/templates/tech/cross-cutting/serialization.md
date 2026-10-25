# {Project Name} — Serialization

> Wire format, codecs, schema management, and encoding strategy.

---

## 1. Codec Architecture

<!-- How encoding/decoding is abstracted and selected. -->

| Codec | Format | Use Case |
|-------|--------|----------|
| {e.g., BinaryCodec} | {e.g., SBE} | {Production} |
| {e.g., TextCodec} | {e.g., JSON / delimited text} | {Debugging, testing} |

## 2. Schema Definition

<!-- Where the schema lives and how it's maintained. -->

| Schema File | Format | Generated Output |
|------------|--------|-----------------|
| {path} | {e.g., SBE XML, Protobuf, Avro} | {Generated classes or files} |

## 3. Message Layout

### {Message Name}

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| {field} | {type} | {bytes} | {e.g., fixed-point, enum mapping} |

## 4. Versioning and Evolution

- {Rule 1, e.g., "Fields may be added at the end only"}
- {Rule 2, e.g., "Removed fields become reserved padding"}

## 5. Performance Characteristics

| Codec | Encode Cost | Decode Cost | Allocation |
|-------|------------|------------|------------|
| {codec} | {estimate} | {estimate} | {Yes/No — flyweight?} |

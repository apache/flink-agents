# API identification rules

This file defines the interfaces covered by API compatibility management in
Flink Agentic Streams. Developers, coding agents, and checking tools use the same scope.
Paths are relative to the repository root and scanned recursively; `**` matches
any directory depth.

## Included scope

| Paths | Identification rules |
| --- | --- |
| `api/src/main/java/org/apache/flink/agenticstreams/api/`<br>`python/flink_agentic_streams/api/` | Code APIs, framework configuration options, YAML fields, and Resource reference names that are not classified `Internal`. Code APIs include user-facing types, public members, extension points, and supported import paths. |
| `integrations/**/src/main/java/`<br>`python/flink_agentic_streams/integrations/` | Initialization parameters declared through `ResourceOption` and the framework's rules for parsing those parameters. Resource implementations must follow the contracts of their API-module interfaces. |

- **YAML API:** Compatibility covers field names, nesting, types, requiredness,
  default values, accepted values, and behavior. YAML aliases are also covered.
- **Framework configuration and Resource parameters:** Compatibility covers
  parameter names, types, requiredness, default values, accepted values, and
  behavior. Resource parameters are declared through `ResourceOption`.
- **YAML schema generation:** `docs/yaml-schema.json` is generated from the Python
  YAML definitions; edit the source definitions rather than the schema.
- `ResourceName` constants and YAML aliases have their own classifications,
  separate from the parameters of the Resource they identify.
- State and ActionState access APIs are covered by this document. Compatibility
  of persisted state formats and checkpoint/savepoint recovery is outside this
  document's scope.

## Exclusions

- Test code, including `python/flink_agentic_streams/api/**/tests/**` and
  `python/flink_agentic_streams/integrations/**/tests/**`.
- Third-party options passed through Integration parameters such as
  `additional_kwargs` are excluded. The pass-through parameter itself and
  Flink Agentic Streams' handling rules remain covered.
- Integration implementation class names and fully qualified class-path references.

See [API Stability Guidelines for Contributors](contribution-guides/api-stability-guidelines.md)
for guidance on marking API stability.

See [API Stability and Compatibility](docs/content/docs/development/api-stability.md)
for compatibility guarantees and lifecycle rules.

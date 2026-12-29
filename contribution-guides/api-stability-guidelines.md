# API Stability Guidelines for Contributors

This guide explains how to declare and maintain API stability when contributing
to Flink Agentic Streams. [API.md](../API.md) defines which interfaces are covered;
[API Stability and Compatibility](../docs/content/docs/development/api-stability.md)
defines the user-facing guarantees and lifecycle rules.

The examples below illustrate marker usage; they do not assign stability
classifications to existing APIs.

## Adding or changing an interface

- Use `API.md` to identify affected interfaces. Mark new user-facing interfaces
  and members `Experimental`; reserve `Internal` for internal implementations.
- For partially implemented features, set `inProgress` / `in_progress` and omit
  `since`. Clear the flag and set `since` when the feature is complete and its
  applicable Java/Python/YAML interfaces are consistent. Language-specific
  capabilities should be agreed upon during design review.
- Review signature and behavior changes against the compatibility policy.
  Update declarations, implementations, documentation, and relevant tests together.
- Record breaking changes and migration instructions in
  `migration/<target-version>.md`, including changes to `Experimental` APIs.
  Release notes summarize upgrade impacts and link to the migration instructions.

## Metadata

| Marker | Metadata |
| --- | --- |
| `Stable` | `since`: first official release under this classification. |
| `Experimental` | `since`: first official release of the complete Experimental interface. For incomplete features, set `inProgress` (Java) / `in_progress` (Python) and omit `since`. |
| `Internal` | Internal implementation; no `since` or compatibility guarantee. |
| `Deprecated` | Separate deprecation version; preserve the original classification and its `since`. Document replacement APIs or withdrawal guidance in Javadoc (Java) or docstrings (Python). |

On promotion, replace `Experimental` with `Stable` and record the promotion
release in `since`.
Dates and review/removal deadlines are not stored on declarations.

Review and removal periods use calendar months from official release dates.
If the target month has no corresponding day, use its last day.

## Java

Import `Stable`, `Experimental`, and `Internal` from
`org.apache.flink.agenticstreams.api.annotation`. They support types, methods,
constructors, and fields. Use Java's standard `Deprecated` separately.

Use fixed release constants from `ApiVersions` for lifecycle versions, for example
`@Stable(since = ApiVersions.V1_0_0)`. Add constants as new releases are needed;
never change an existing constant's value or use a moving current-version alias,
because these versions record API history.

The Java examples below assume the referenced release constants have been added
to `ApiVersions`.

```java
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;

@Stable(since = ApiVersions.V1_0_0)
public interface Example {
    void existingMethod();

    @Experimental(since = ApiVersions.V1_1_0)
    default void newMethod() {}

    @Experimental(inProgress = true)
    default void incompleteMethod() {}

    /** @deprecated Since 1.2.0. Use existingMethod() instead. */
    @Stable(since = ApiVersions.V1_0_0)
    @Deprecated(since = ApiVersions.V1_2_0)
    void oldMethod();
}
```

Annotations appear in Javadoc and can be read at runtime.

## Python classes and methods

Import `stable`, `experimental`, `internal`, and `deprecated` from
`flink_agentic_streams.api.stability`. Use them on classes, functions, and methods.
For fields, use `typing.Annotated` as described below.

Import fixed version constants from `flink_agentic_streams.api.api_versions`. Add constants
as releases are needed and never change an existing value. The Python examples
below assume the referenced release constants have been defined.

```python
from flink_agentic_streams.api.api_versions import V1_0_0, V1_1_0, V1_2_0
from flink_agentic_streams.api.stability import deprecated, experimental, stable

@stable(since=V1_0_0)
class Example:
    def existing_method(self):
        ...

    @experimental(since=V1_1_0)
    def new_method(self):
        ...

    @experimental(in_progress=True)
    def incomplete_method(self):
        ...

    @deprecated(since=V1_2_0)
    @stable(since=V1_0_0)
    def old_method(self):
        """Use existing_method instead."""
        ...
```

For descriptors, the recommended order keeps `property`, `classmethod`, or
`staticmethod` outermost. Both orders with lifecycle decorators are supported.
For abstract methods, keep `abstractmethod` directly on the function:

```python
@classmethod
@experimental(since=V1_1_0)
@abstractmethod
def create(cls):
    ...
```

## Python fields

Use standard `typing.Annotated` with the same immutable metadata objects used by
the decorators. The field's value and runtime type remain unchanged.

```python
from typing import Annotated
from flink_agentic_streams.api.api_versions import V1_0_0, V1_1_0, V1_2_0
from flink_agentic_streams.api.stability import Deprecated, Experimental, Stable, stable

@stable(since=V1_0_0)
class Names:
    EXISTING: str = "existing"
    NEW: Annotated[str, Experimental(since=V1_1_0)] = "new"
    OLD: Annotated[
        str, Stable(since=V1_0_0),
        Deprecated(since=V1_2_0),
    ] = "old"
```

`Internal()` and `Experimental(in_progress=True)` work in `Annotated` as well.

Mark a public type alias the same way, next to any existing metadata:

```python
MediaSource = Annotated[
    Base64Source | UrlSource,
    Field(discriminator="type"),
    Experimental(since=V1_0_0),
]
```

The marker classifies the alias itself. The types in a union and the fields that
use the alias keep their own classifications. Give an alias used only within its
module a leading underscore instead of a marker.

The [Python typing specification](https://typing.python.org/en/latest/spec/enums.html#defining-members)
does not allow annotations on enum member assignments. Mark individual enum
members in a separate block that type checkers skip:

```python
from typing import TYPE_CHECKING, Annotated

@stable(since=V1_0_0)
class Color(str, Enum):
    RED = "red"
    BLUE = "blue"

    # Keep enum assignments unannotated so type checkers infer their literal values.
    if not TYPE_CHECKING:
        BLUE: Annotated[str, Experimental(since=V1_1_0)]
```

Declare only names that the enum assigns, and give them no value in the block.

Use the same metadata on parameter types when a `Stable` constructor or factory
accepts an experimental option, for example
`budget: Annotated[ReActLoopBudget | None, Experimental(since=V1_0_0)] = None`.
The parameter's explicit classification takes precedence over the callable's.

## YAML declarations

Declare YAML lifecycles in Python independently of Java and Python code API
markers. Use `_lifecycle_metadata` from `flink_agentic_streams.api.yaml._lifecycle` in
[specs.py](../python/flink_agentic_streams/api/yaml/specs.py) for models and fields.

```python
class ExampleSpec(BaseModel):
    model_config = ConfigDict(
        json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )
    name: str
    label: str | None = Field(
        default=None,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_1_0)),
    )
```

Fields inherit the model's classification and version unless explicitly
overridden. Mark new fields on published models `Experimental`. Deprecation
applies only to the declaration being retired. Keep its original classification
and pass `deprecated=Deprecated(since=V1_2_0)` and, when available,
`replacement="new_name"` to `_lifecycle_metadata` or `_Alias`.

Declare YAML lifecycles for shared models and enums in
`_DEFINITION_LIFECYCLES` in `specs.py`. These declarations are independent
of Python API markers.

In [aliases.py](../python/flink_agentic_streams/api/yaml/aliases.py), use `_Alias` for
new and migrated entries. Classify each resource mapping by resource type,
language and name, and each event alias by name. Classify aliases independently
of their targets and resource parameters.

```python
# Inside a language bucket in _CLAZZ_ALIAS_DEFINITIONS
{"ollama": _Alias(ResourceName.ChatModel.OLLAMA_SETUP, Stable(since=V1_0_0))}
# In _EVENT_ALIAS_DEFINITIONS
{"input": _Alias(EventType.InputEvent, Stable(since=V1_0_0))}
```

Keep both alias tables in sync with Java. The schema exports classified
entries under `x-clazz-aliases` and `x-event-aliases`, without their targets.

After updating YAML declarations, regenerate the JSON Schema from the
repository root.

```bash
python -m flink_agentic_streams.api.yaml.specs > docs/yaml-schema.json
```

## Configuration and Resource parameters

Declare framework configuration options with `ConfigOption`. In Java, annotate
the field. In Python, use `typing.Annotated` on the field type. When adding an
option to a published configuration class, explicitly mark it `Experimental`.

```java
@Experimental(since = ApiVersions.V1_1_0)
public static final ConfigOption<Integer> MAX_ATTEMPTS =
        ConfigOption.builder("request.max-attempts", Integer.class)
                .defaultValue(3)
                .constraint(NumericRange.atLeast(1))
                .build();
```

```python
MAX_ATTEMPTS: Annotated[ConfigOption[int], Experimental(since=V1_1_0)] = ConfigOption(
    "request.max-attempts",
    int,
    default=3,
    constraint=NumericRange.at_least(1),
)
```

The factory method determines which bounds are inclusive. To allow 1 through 5
attempts, use `NumericRange.closed(1, 5)` in either language. For a strictly
positive floating-point value, use `NumericRange.greaterThan(0.0)` in Java or
`NumericRange.greater_than(0.0)` in Python. Python also supports direct
construction, for example `NumericRange(minimum=1)` for an inclusive lower bound.

Use `AllowedValues` for a fixed set of choices.

For a required option, omit the default and use `required()` on the Java
builder or `required=True` in Python.
Making an existing option required or narrowing its accepted values can break
previously valid configurations.

To deprecate a configuration option, record its first deprecated release
on the field with `@Deprecated(since = ApiVersions.V1_2_0)` in Java or
`Deprecated(since=V1_2_0)` in Python's `Annotated` metadata. Describe the
migration in the Java field's Javadoc or in a Python attribute docstring
immediately after the option assignment.

Declare built-in Resource initialization parameters with `ResourceOption` on a
`ResourceConfiguration` subclass. Set its `RESOURCE_NAME` class constant to the
owning implementation's `ResourceName` constant in that language. Use public
static final option fields in Java and class attributes in Python. The same
classification and inheritance rules apply as for framework configuration options.

Construct the configuration from descriptor arguments in Java or constructor
arguments in Python. Read validated values with `get(option)` when initializing
the SDK. Keep provider-specific conversions and defaults in the integration.

## Classification inheritance

The same rules apply to Java and Python:

- A class's classification is the default for its unmarked members. Nested
  classes can use the nearest enclosing type's classification.
- A member with its own marker uses that classification and its own metadata,
  including `since`, instead of the class's.
- New public APIs and new members of published classes must be explicitly
  `Experimental`, even when the class is `Stable`.

For example, suppose `Example` and `existing_method` were published in 1.0.0,
and `new_method` is added in 1.1.0:

```python
@stable(since=V1_0_0)
class Example:
    def existing_method(self):
        ...

    @experimental(since=V1_1_0)
    def new_method(self):
        ...
```

`existing_method` uses the class's `Stable` classification and `since=V1_0_0`.
`new_method` is `Experimental` since 1.1.0; the class's `Stable` marker does not
make it stable.

A subclass does not automatically take its parent class's marker. Likewise,
an overriding method does not take the overridden method's marker. A method
inherited without overriding keeps its original classification.

If neither a declaration nor any enclosing type supplies a classification,
the declaration is unmarked, not `Internal`. Mark deprecation separately on
the declaration being retired.

## Marker checks

The `API stability markers` CI job checks code APIs and built-in integration
parameters in the scope of [API.md](../API.md), excluding tests. It runs once
per CI run rather than in the OS and version matrices:

- Every public Java type under `org.apache.flink.agenticstreams.api`, and every public
  Python class, module-level function and type alias under `flink_agentic_streams.api`,
  resolves a classification from its own marker or the nearest enclosing type's.
  Members, including `ConfigOption` and `ResourceName` constants, use their type's
  classification unless they carry their own marker.
- In built-in integrations, each `ResourceOption` declared on a
  `ResourceConfiguration` subclass needs a marker on the option or its
  enclosing type. An inherited option keeps the classification at its
  declaration. A subclass must classify its own options independently.
  The check excludes provider methods and per-call arguments.
- Every module-level constant exported through `__all__` under `flink_agentic_streams.api`,
  including one that a package re-exports, has a classification where it is
  assigned.
- Markers carry valid metadata: at most one classification per declaration,
  `since` as a release version such as `1.0.0`, `Experimental` with either
  `since` or `inProgress` / `in_progress`, and deprecation with `since`. This
  includes markers on Python fields and on function and method parameters.
- Only a declaration that is `Stable`, by its own marker or an enclosing one's,
  is deprecated.
- Markers on individual Python enum members are declared under
  `if not TYPE_CHECKING:` and name members that the enum assigns.

YAML lifecycles are validated separately when the YAML schema is generated.

To run the checks locally, from the repository root:

```bash
python3 tools/check-api-stability.py
mvn install -pl api -am -DskipTests
mvn test -pl api -Dtest=ApiStabilityMarkerCheck
mvn test -f integrations/pom.xml -Dtest=ResourceOptionMarkerCheck \
  -DdependenciesToScan=org.apache.flink:flink-agentic-streams-api \
  -Dmaven.test.additionalClasspath="$PWD/api/target/classes"
```

## Managing the API lifecycle

### Reviewing Experimental APIs

For each minor or major release, the Release Manager reviews all `Experimental`
interfaces:

- **With `in_progress`:** Check whether the feature is complete and its applicable
  Java/Python/YAML interfaces are consistent. If so, remove `in_progress` and set
  `since` to that release.
- **Without `in_progress`:** Check whether the interface is ready to become
  `Stable`. It may be promoted as soon as it is ready.

An interface may remain `Experimental` without justification until both one
subsequent minor/major release and three calendar months have elapsed from the
release identified by `since`. At that point, promote it or record why it remains
`Experimental`. Reassess retained interfaces at each subsequent minor/major
release without resetting `since`. For initially incomplete features, this
period starts with the first official release without `in_progress`.

### Deprecating and removing APIs

`Stable` APIs must follow the deprecation process before removal. A replacement
must first be `Stable`; withdrawing a capability without a replacement requires
community agreement and guidance on alternatives or mitigations. `Experimental`
APIs may be changed or removed in a minor/major release without this window.

- Keep the original stability marker and add `Deprecated` with the first
  deprecation version. Document the replacement or withdrawal guidance in
  Javadoc or docstrings.
- Publish deprecation in a minor/major release. Update API documentation,
  `migration/<target-version>.md`, and release notes with the migration guidance
  and earliest removal version and date.
- Remove the API only in a minor/major release after both **two subsequent
  minor/major releases and six months** have elapsed from the first official
  deprecation release. Keep it compatible until removal; retaining it longer
  is allowed.

Patch releases do not introduce deprecation or remove APIs, and do not count
toward the window. Do not reset the deprecation version or reclassify a `Stable`
API to bypass the window.

### Retiring default implementations

New methods on `Stable` extension APIs must first provide default implementations
that preserve existing behavior. Before retiring a default, the method itself
must be `Stable`. Follow the
[default implementation migration process](../docs/content/docs/development/api-stability.md#default-implementations-in-extension-apis)
and announce the migration requirements, earliest retirement version and date,
and compatibility option for that interface. The method remains supported;
do not mark it `Deprecated` merely because its default implementation is retiring.

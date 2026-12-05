# API Stability Guidelines for Contributors

This guide explains how to declare and maintain API stability when contributing
to Flink Agents. [API.md](../API.md) defines which interfaces are covered;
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
`org.apache.flink.agents.api.annotation`. They support types, methods,
constructors, and fields. Use Java's standard `Deprecated` separately.

```java
@Stable(since = "1.0.0")
public interface Example {
    void existingMethod();

    @Experimental(since = "1.1.0")
    default void newMethod() {}

    @Experimental(inProgress = true)
    default void incompleteMethod() {}

    /** @deprecated Since 1.2.0. Use existingMethod() instead. */
    @Stable(since = "1.0.0")
    @Deprecated(since = "1.2.0")
    void oldMethod();
}
```

Annotations appear in Javadoc and can be read at runtime.

## Python classes and methods

Import `stable`, `experimental`, `internal`, and `deprecated` from
`flink_agents.api.stability`. Use them on classes, functions, and methods.
For fields, use `typing.Annotated` as described below.

```python
from flink_agents.api.stability import deprecated, experimental, stable

@stable(since="1.0.0")
class Example:
    def existing_method(self):
        ...

    @experimental(since="1.1.0")
    def new_method(self):
        ...

    @experimental(in_progress=True)
    def incomplete_method(self):
        ...

    @deprecated(since="1.2.0")
    @stable(since="1.0.0")
    def old_method(self):
        """Use existing_method instead."""
        ...
```

For descriptors, the recommended order keeps `property`, `classmethod`, or
`staticmethod` outermost. Both orders with lifecycle decorators are supported.
For abstract methods, keep `abstractmethod` directly on the function:

```python
@classmethod
@experimental(since="1.1.0")
@abstractmethod
def create(cls):
    ...
```

## Python fields

Use standard `typing.Annotated` with the same immutable metadata objects used by
the decorators. The field's value and runtime type remain unchanged.

```python
from typing import Annotated
from flink_agents.api.stability import Deprecated, Experimental, Stable, stable

@stable(since="1.0.0")
class Names:
    EXISTING: str = "existing"
    NEW: Annotated[str, Experimental(since="1.1.0")] = "new"
    OLD: Annotated[
        str, Stable(since="1.0.0"),
        Deprecated(since="1.2.0"),
    ] = "old"
```

`Internal()` and `Experimental(in_progress=True)` work in `Annotated` as well.

## YAML declarations

TODO: Add declaration rules and examples once YAML lifecycle markers are
implemented.

## Configuration and Resource parameters

Declare framework configuration options with `ConfigOption`. In Java, annotate
the field. In Python, use `typing.Annotated` on the field type. When adding an
option to a published configuration class, explicitly mark it `Experimental`.

```java
@Experimental(since = "1.1.0")
public static final ConfigOption<Integer> MAX_ATTEMPTS =
        ConfigOption.builder("request.max-attempts", Integer.class)
                .defaultValue(3)
                .constraint(NumericRange.atLeast(1))
                .build();
```

```python
MAX_ATTEMPTS: Annotated[ConfigOption[int], Experimental(since="1.1.0")] = ConfigOption(
    "request.max-attempts",
    int,
    default=3,
    constraint=NumericRange(minimum=1),
)
```

Numeric bounds are inclusive. To allow 1 through 5 attempts, use
`NumericRange.closed(1, 5)` in Java or `NumericRange(minimum=1, maximum=5)`
in Python. Use `AllowedValues` for a fixed set of choices.

For a required option, omit the default and use `required()` on the Java
builder or `required=True` in Python.
Making an existing option required or narrowing its accepted values can break
previously valid configurations.

To deprecate a configuration option, record its first deprecated release
on the field with `@Deprecated(since = "...")` in Java or
`Deprecated(since="...")` in Python's `Annotated` metadata. Describe the
migration in the Java field's Javadoc or in a Python attribute docstring
immediately after the option assignment.

TODO: Add declaration rules and examples for `ResourceOption` once its API is
finalized.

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
@stable(since="1.0.0")
class Example:
    def existing_method(self):
        ...

    @experimental(since="1.1.0")
    def new_method(self):
        ...
```

`existing_method` uses the class's `Stable` classification and `since="1.0.0"`.
`new_method` is `Experimental` since 1.1.0; the class's `Stable` marker does not
make it stable.

A subclass does not automatically take its parent class's marker. Likewise,
an overriding method does not take the overridden method's marker. A method
inherited without overriding keeps its original classification.

If neither a declaration nor any enclosing type supplies a classification,
the declaration is unmarked, not `Internal`. Mark deprecation separately on
the declaration being retired.

## Marker checks

Two unit tests check the declarations that `API.md` covers:
`ApiStabilityMarkerCheckTest` in the `api` module for Java, and
`flink_agents/api/tests/test_api_stability_markers.py` for Python.

- Every public Java type under `org.apache.flink.agents.api`, and every public
  Python class and module-level function under `flink_agents.api`, resolves a
  classification from its own marker or the nearest enclosing type's. Members
  use their type's classification unless they carry their own marker.
- Markers carry valid metadata: at most one classification per declaration,
  `since` as a release version such as `1.0.0`, `Experimental` with either
  `since` or `inProgress` / `in_progress`, and deprecation with `since`.

Declarations that were not classified when the checks were added are listed in
`tools/api-stability/unmarked-java-types.txt` and
`tools/api-stability/unmarked-python-apis.txt`. When you mark a listed
declaration, delete its line: a check fails both for a listed declaration that
is now classified or removed and for an unlisted one without a marker. Do not
add entries for new declarations.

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

---
title: API Stability and Compatibility
weight: 11
type: docs
---
<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->

# API Stability and Compatibility

API stability tells you which interfaces you can rely on when upgrading Flink
Agentic Streams.

{{< hint info >}}
API compatibility guarantees apply from version 1.0 onward.
{{< /hint >}}

## Which interfaces are covered?

The policy covers:

- **Java and Python APIs:** APIs you call, interfaces you implement, and base
  classes you extend, including State and ActionState access APIs and
  `ResourceName` constants.
- **YAML APIs:** Fields and aliases used to define agents and their resources.
- **Configuration:** Framework configuration options and built-in Integration
  parameters.

The following are not covered:

- Integration implementation class names and fully qualified class-path references.
- Options interpreted entirely by third parties inside pass-through parameters
  such as `additional_kwargs`. The pass-through parameter itself and Flink Agentic Streams'
  handling rules remain covered.

## API stability levels

| API marker | What it means for your application |
| --- | --- |
| `Stable` | You can upgrade Flink Agentic Streams without changing code or configuration that uses these APIs. Removal requires advance notice and a migration window. |
| `Experimental` | A public interface that is not yet stable. It may change or be removed in a minor or major release without a deprecation window. |
| `Internal` | An internal implementation, not a supported user interface. No compatibility guarantee. |
| `Deprecated` | A `Stable` interface scheduled for retirement. It retains its compatibility guarantees until removal; migrate according to its documentation and release notes. |

## API lifecycle

Versions use `major.minor.patch`: `1.3.2` to `2.0.0` is a major release,
`1.3.2` to `1.4.0` is a minor release, and `1.3.2` to `1.3.3` is a patch release.
Lifecycle changes happen in minor or major releases, which follow the same rules.
Release counts below include minor and major releases only; patch releases do
not count.

{{< mermaid class="api-lifecycle" >}}
%%{init: {"flowchart": {"htmlLabels": false, "rankSpacing": 65}}}%%
graph TD
    E["Experimental"] -->|"Promote when ready"| S["Stable"]
    S -->|"Announce deprecation"| D["Stable + Deprecated"]
    D -->|"Remove after 2 subsequent releases AND 6 months"| R["Removed"]
    E -->|"Remove without a deprecation window"| R
{{< /mermaid >}}

| Change | When it can happen |
| --- | --- |
| `Experimental` → `Stable` | Reviewed for each minor or major release and may be promoted as soon as it is ready. |
| `Experimental` → changed or removed | In a minor/major release, without a deprecation window. |
| `Stable` → `Deprecated` | In a minor/major release, with migration guidance. A replacement must already be `Stable`; withdrawing a capability without a replacement requires community agreement and guidance on alternatives or mitigations. |
| `Deprecated` → removed | Only after **two subsequent minor/major releases AND six months** from the first deprecation release. The API may be retained longer. |

Deprecation periods start with the first official deprecation release.
Both the release count and elapsed time must be satisfied; a faster release
cadence does not shorten the calendar period.

Patch releases keep both `Stable` and `Experimental` APIs compatible, do not
change lifecycle status, and do not count toward these periods. Deprecated APIs
keep their compatibility guarantees until removal. API documentation and release
notes provide migration guidance and the earliest removal version and date.

## How to check an API's stability

Look at the API declaration in the source code or its API reference documentation:

1. Check the class, function, method, or field you want to use for a stability
   marker.
2. If a member has no stability marker, use the classification of its enclosing
   class. A member's own marker takes precedence over the class's marker.
3. Check separately for `Deprecated` and read its migration guidance. A deprecated
   API remains usable until its announced removal.

The following illustrative API has three methods with different upgrade
expectations:

{{< tabs "Reading API markers" >}}
{{< tab "Python" >}}

```python
from flink_agentic_streams.api.stability import deprecated, experimental, stable

@stable(since="1.0.0")
class Example:
    def read(self):
        ...

    @experimental(since="1.1.0")
    def preview(self):
        ...

    @deprecated(since="1.2.0")
    def old_read(self):
        """Use read instead."""
        ...
```

{{< /tab >}}
{{< tab "Java" >}}

```java
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;

@Stable(since = "1.0.0")
public class Example {
    public void read() {}

    @Experimental(since = "1.1.0")
    public void preview() {}

    /** @deprecated Use read() instead. */
    @Deprecated(since = "1.2.0")
    public void oldRead() {}
}
```

{{< /tab >}}
{{< /tabs >}}

| API | How to read its markers |
| --- | --- |
| `read` | Uses the class's `Stable` marker: stable since 1.0.0. |
| `preview` | Uses its own `Experimental` marker: experimental since 1.1.0, even though the class is stable. A minor or major upgrade may require code changes. |
| `old_read` / `oldRead` | Uses the class's `Stable` marker and adds `Deprecated`: stable since 1.0.0, deprecated since 1.2.0. Migrate to `read` before removal. |

An `Experimental` API marked `in_progress` (`inProgress` in Java) is only
partially implemented.

Class defaults apply to members declared within the class. A subclass or a method
that overrides a parent method does not automatically acquire the parent's
marker. A method inherited without overriding retains its original classification.
If no marker applies, the API has no declared stability classification.

Resource names, YAML aliases, and parameters may have different stability
classifications. Check the markers of the parameters you use.

## What compatibility means

Where this policy guarantees compatibility, existing Java and Python source code
continues to work without changes. Existing YAML and configuration remain valid
and retain their documented behavior. Java binary compatibility is not guaranteed,
so you may need to recompile your application after upgrading. Patch releases aim
to preserve binary compatibility.

### Default implementations in extension APIs

If you extend a framework class or implement an interface, you may rely on a
method's default implementation. When that default is retired, you need to
provide your own implementation. The method itself remains supported.

- **When announced:** The release notes identify the method to implement, the
  earliest retirement version and date, and a temporary compatibility option or
  environment variable for that interface.
- **During migration:** From the announcement release, applications that still
  rely on the default report an error. Implement the method, or enable the
  interface's compatibility option to keep using the default with a warning.
  The window lasts at least **two subsequent minor/major releases AND six months**
  from the announcement release.
- **After the window:** The default may be removed and the method made abstract.
  Once removed, you must provide an implementation; the compatibility option no
  longer takes effect.

## Upgrading an application

Read the release notes for the versions you are upgrading across, especially
changes to `Experimental` interfaces. Breaking changes and migration instructions
are maintained in `migration/<target-version>.md` in the repository and linked
from release notes. For deprecated APIs, Javadoc or Python docstrings describe
the replacement or withdrawal guidance. Follow these instructions before the
announced removal release.

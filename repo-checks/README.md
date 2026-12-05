# Repository checks

Tests of this repository's own workflows, settings, pins, and documents, kept apart from the tools' fixture tests.
This module has test sources only and is not published; the root build runs it with the other modules, and
`./mvnw -B -s settings.xml -Pdocuments test` selects its document checks.

# Shared Makefile for every mc-plugin-* repository. Keep it byte-identical
# across repositories: per-project details are detected below.

# paper_api:api_target:java, where 26.4.+ is the newest build of any 26.4 patch
# and channel. Gradle looks for a newer one once a day.
PAPER_TARGETS := \
	26.1.+:26.1:25 \
	26.2.+:26.2:25 \
	26.3.+:26.3:25 \
	26.4.+:26.4:25

# Number of Paper targets build-all runs at once. Override with JOBS=n.
JOBS ?= $(words $(PAPER_TARGETS))

# Multi-project builds keep the plugin in a subproject (e.g. ban-sync/);
# single-project builds keep it at the root (MODULE is empty).
MODULE := $(patsubst %/src/main/resources/plugin.yml,%,$(wildcard */src/main/resources/plugin.yml))
# Shaded builds (Shadow plugin applied in the root build) ship the shadowJar.
JAR_TASK := $(if $(shell grep -l 'com.gradleup.shadow' build.gradle.kts 2>/dev/null),shadowJar,jar)
LIBS_DIR = $(if $(MODULE),$(MODULE)/)build/$(1)/libs

API_TARGETS := $(foreach e,$(PAPER_TARGETS),$(word 2,$(subst :, ,$(e))))
TARGET_RULES := $(addprefix build-target-,$(API_TARGETS))

.PHONY: wrapper test build build-all clean $(TARGET_RULES)

# Only needed to change the Gradle version; requires a system Gradle.
wrapper:
	gradle wrapper

# Database contract tests in the sync plugins are skipped unless the matching
# SYNC_TEST_* environment variables point at a real database.
test:
	./gradlew --no-daemon test

# Test and build using the default Paper target in build.gradle.kts (build/).
build:
	./gradlew --no-daemon clean test $(JAR_TASK)

# Test and build a jar for every Paper target into dist/<api_target>/, JOBS at a
# time. Each target has its own build/<api_target>/ and Gradle project cache.
build-all:
	@$(MAKE) --no-print-directory -j$(JOBS) --output-sync=target $(TARGET_RULES)

$(TARGET_RULES): build-target-%:
	@entry='$(strip $(foreach e,$(PAPER_TARGETS),$(if $(filter $*,$(word 2,$(subst :, ,$(e)))),$(e))))'; \
	paper_api=$${entry%%:*}; java=$${entry##*:}; \
	echo "==> Building $(notdir $(CURDIR)) for Paper $* (API $$paper_api, Java $$java)"; \
	./gradlew --no-daemon --project-cache-dir=.gradle/target-$* clean test $(JAR_TASK) \
		-PpaperApiVersion="$$paper_api" \
		-PpaperApiTarget="$*" \
		-PjavaVersion="$$java" || exit 1; \
	jar=$$(ls $(call LIBS_DIR,$*)/*.jar 2>/dev/null | grep -v -- '-plain\.jar$$' | head -n1); \
	[ -n "$$jar" ] || { echo "No jar found in $(call LIBS_DIR,$*)" >&2; exit 1; }; \
	rm -rf "dist/$*" && mkdir -p "dist/$*" && cp "$$jar" "dist/$*/" || exit 1; \
	(cd "dist/$*" && sha256sum "$$(basename "$$jar")" > "$$(basename "$$jar").sha256")

clean:
	./gradlew clean
	rm -rf build $(addsuffix build,$(dir $(wildcard */build.gradle.kts))) dist .gradle/target-*

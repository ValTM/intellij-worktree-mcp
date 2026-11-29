WEBSTORM ?= $(HOME)/Applications/WebStorm.app
JBR ?= $(WEBSTORM)/Contents/jbr/Contents/Home
GRADLE ?= $(firstword $(wildcard $(HOME)/.gradle/wrapper/dists/gradle-9.3.1-bin/*/gradle-9.3.1/bin/gradle))

.PHONY: build build-dev test sandbox compatibility sign
build: TASK = buildPlugin
build-dev: DEV_TIMESTAMP := $(shell date -u +%Y%m%d%H%M%S)
build-dev: TASK = buildPlugin -PdevTimestamp=$(DEV_TIMESTAMP)
test: TASK = test
sandbox: TASK = runIde
compatibility: TASK = verifyPlugin
sign: TASK = signPlugin verifyPluginSignature


build build-dev test sandbox compatibility sign:
	@test -n "$(GRADLE)" && test -x "$(GRADLE)" || { echo 'Set GRADLE to a Gradle 9.3.1 executable.' >&2; exit 1; }
	@test -x "$(JBR)/bin/java" || { echo 'Set JBR to the bundled JetBrains Runtime home.' >&2; exit 1; }
	JAVA_HOME="$(JBR)" "$(GRADLE)" --no-daemon -PwebstormPath="$(WEBSTORM)" $(TASK)
	@if [ "$@" = build-dev ]; then \
		find build/distributions -maxdepth 1 -type f -name 'intellij-worktree-mcp-*.dev.*.zip' \
			! -name 'intellij-worktree-mcp-*.dev.$(DEV_TIMESTAMP).zip' -delete; \
	fi

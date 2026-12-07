CC ?= gcc

.PHONY: all build test test-asan test-tsan bench clean

all: build

build:
	$(MAKE) -C core/c build CC=$(CC)

test:
	$(MAKE) -C core/c test CC=$(CC)

test-asan:
	$(MAKE) -C core/c test-asan CC=$(CC)

test-tsan:
	$(MAKE) -C core/c test-tsan CC=$(CC)

bench:
	$(MAKE) -C core/c bench CC=$(CC)

clean:
	$(MAKE) -C core/c clean

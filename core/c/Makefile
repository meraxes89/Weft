CC         ?= gcc
CFLAGS     ?= -O2 -std=c11 -Wall -Wextra -Werror -pthread -D_GNU_SOURCE
CPPFLAGS   ?= -Iinclude
ASAN_FLAGS  = -O1 -g -fno-omit-frame-pointer -fsanitize=address,undefined
TSAN_FLAGS  = -O1 -g -fno-omit-frame-pointer -fsanitize=thread

BUILD_DIR   = build
OBJ_DIR     = $(BUILD_DIR)/obj
BIN_DIR     = $(BUILD_DIR)/bin
ASAN_OBJ    = $(BUILD_DIR)/asan/obj
ASAN_BIN    = $(BUILD_DIR)/asan/bin
TSAN_OBJ    = $(BUILD_DIR)/tsan/obj
TSAN_BIN    = $(BUILD_DIR)/tsan/bin

CORE_SRCS = \
	src/triad/weft.c \
	src/fanout/fanout.c \
	src/fanout/fanout_hp.c \
	src/fanout/frame_cursor.c \
	src/fanout/fanout_simd.c

CORE_HDRS = \
	include/weft/weft.h \
	include/weft/fanout.h \
	include/weft/fanout_hp.h \
	include/weft/frame_cursor.h \
	include/weft/fanout_simd.h \
	include/weft/weft_hist.h

CORE_OBJS      = $(patsubst src/%.c,$(OBJ_DIR)/%.o,$(CORE_SRCS))
CORE_ASAN_OBJS = $(patsubst src/%.c,$(ASAN_OBJ)/%.o,$(CORE_SRCS))
CORE_TSAN_OBJS = $(patsubst src/%.c,$(TSAN_OBJ)/%.o,$(CORE_SRCS))

LITMUS_TESTS = \
	L1-tear \
	L2-writer-steps \
	L3-reader-steps \
	L4-freshness \
	L5-progress \
	L6-ownership \
	L7-revocation \
	L8-envelope \
	L9-cross-beam \
	L10-nested-revocation \
	L12-canary-corruption \
	L13-claim-retry \
	L14-mixed-endianness \
	L15-huge-payload \
	L16-rapid-reclaim

TSAN_LITMUS = L1-tear L4-freshness L6-ownership L7-revocation L16-rapid-reclaim

.PHONY: all build test test-asan test-tsan bench clean

all: build

build: $(BIN_DIR)/litmus_runner $(BIN_DIR)/fanout_test $(BIN_DIR)/fanout_hp_test \
       $(BIN_DIR)/fanout_simd_test $(BIN_DIR)/weft_hist_test

# --- Object compilation ---

$(OBJ_DIR)/%.o: src/%.c $(CORE_HDRS)
	@mkdir -p $(dir $@)
	$(CC) $(CPPFLAGS) $(CFLAGS) -c $< -o $@

$(ASAN_OBJ)/%.o: src/%.c $(CORE_HDRS)
	@mkdir -p $(dir $@)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(ASAN_FLAGS) -c $< -o $@

$(TSAN_OBJ)/%.o: src/%.c $(CORE_HDRS)
	@mkdir -p $(dir $@)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(TSAN_FLAGS) -c $< -o $@

# --- Release binaries ---

$(BIN_DIR)/weft_bench: $(OBJ_DIR)/triad/weft.o bench/weft_bench.c $(CORE_HDRS)
	@mkdir -p $(BIN_DIR)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $(OBJ_DIR)/triad/weft.o bench/weft_bench.c

$(BIN_DIR)/litmus_runner: $(CORE_OBJS) tests/litmus_runner.c $(CORE_HDRS)
	@mkdir -p $(BIN_DIR)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $(CORE_OBJS) tests/litmus_runner.c

$(BIN_DIR)/fanout_test: $(CORE_OBJS) tests/fanout_test.c $(CORE_HDRS)
	@mkdir -p $(BIN_DIR)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $(CORE_OBJS) tests/fanout_test.c

$(BIN_DIR)/fanout_hp_test: $(CORE_OBJS) tests/fanout_hp_test.c $(CORE_HDRS)
	@mkdir -p $(BIN_DIR)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $(CORE_OBJS) tests/fanout_hp_test.c

$(BIN_DIR)/fanout_simd_test: $(CORE_OBJS) tests/fanout_simd_test.c $(CORE_HDRS)
	@mkdir -p $(BIN_DIR)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $(CORE_OBJS) tests/fanout_simd_test.c

$(BIN_DIR)/weft_hist_test: tests/weft_hist_test.c $(CORE_HDRS)
	@mkdir -p $(BIN_DIR)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ tests/weft_hist_test.c

# --- ASan/UBSan binaries ---

$(ASAN_BIN)/litmus_runner: $(CORE_ASAN_OBJS) tests/litmus_runner.c $(CORE_HDRS)
	@mkdir -p $(ASAN_BIN)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(ASAN_FLAGS) -o $@ $(CORE_ASAN_OBJS) tests/litmus_runner.c

$(ASAN_BIN)/fanout_test: $(CORE_ASAN_OBJS) tests/fanout_test.c $(CORE_HDRS)
	@mkdir -p $(ASAN_BIN)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(ASAN_FLAGS) -o $@ $(CORE_ASAN_OBJS) tests/fanout_test.c

$(ASAN_BIN)/fanout_hp_test: $(CORE_ASAN_OBJS) tests/fanout_hp_test.c $(CORE_HDRS)
	@mkdir -p $(ASAN_BIN)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(ASAN_FLAGS) -o $@ $(CORE_ASAN_OBJS) tests/fanout_hp_test.c

$(ASAN_BIN)/fanout_simd_test: $(CORE_ASAN_OBJS) tests/fanout_simd_test.c $(CORE_HDRS)
	@mkdir -p $(ASAN_BIN)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(ASAN_FLAGS) -o $@ $(CORE_ASAN_OBJS) tests/fanout_simd_test.c

$(ASAN_BIN)/weft_hist_test: tests/weft_hist_test.c $(CORE_HDRS)
	@mkdir -p $(ASAN_BIN)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(ASAN_FLAGS) -o $@ tests/weft_hist_test.c

# --- TSan binaries ---

$(TSAN_BIN)/litmus_runner: $(CORE_TSAN_OBJS) tests/litmus_runner.c $(CORE_HDRS)
	@mkdir -p $(TSAN_BIN)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(TSAN_FLAGS) -o $@ $(CORE_TSAN_OBJS) tests/litmus_runner.c

$(TSAN_BIN)/fanout_test: $(CORE_TSAN_OBJS) tests/fanout_test.c $(CORE_HDRS)
	@mkdir -p $(TSAN_BIN)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(TSAN_FLAGS) -o $@ $(CORE_TSAN_OBJS) tests/fanout_test.c

$(TSAN_BIN)/fanout_hp_test: $(CORE_TSAN_OBJS) tests/fanout_hp_test.c $(CORE_HDRS)
	@mkdir -p $(TSAN_BIN)
	$(CC) $(CPPFLAGS) $(CFLAGS) $(TSAN_FLAGS) -o $@ $(CORE_TSAN_OBJS) tests/fanout_hp_test.c

# --- Targets ---

bench: $(BIN_DIR)/weft_bench
	./$(BIN_DIR)/weft_bench

test: build
	./$(BIN_DIR)/fanout_test
	./$(BIN_DIR)/fanout_hp_test
	./$(BIN_DIR)/fanout_simd_test
	./$(BIN_DIR)/weft_hist_test
	@for t in $(LITMUS_TESTS); do \
		echo "=== $$t ==="; \
		./$(BIN_DIR)/litmus_runner $$t || exit 1; \
	done

test-asan: $(ASAN_BIN)/fanout_test $(ASAN_BIN)/fanout_hp_test $(ASAN_BIN)/fanout_simd_test \
           $(ASAN_BIN)/weft_hist_test $(ASAN_BIN)/litmus_runner
	./$(ASAN_BIN)/fanout_test
	./$(ASAN_BIN)/fanout_hp_test
	./$(ASAN_BIN)/fanout_simd_test
	./$(ASAN_BIN)/weft_hist_test
	@for t in $(TSAN_LITMUS) L8-envelope L12-canary-corruption L13-claim-retry; do \
		echo "=== ASan/UBSan $$t ==="; \
		./$(ASAN_BIN)/litmus_runner $$t || exit 1; \
	done

test-tsan: $(TSAN_BIN)/fanout_test $(TSAN_BIN)/fanout_hp_test $(TSAN_BIN)/litmus_runner
	./$(TSAN_BIN)/fanout_test
	./$(TSAN_BIN)/fanout_hp_test
	@for t in $(TSAN_LITMUS); do \
		echo "=== TSan $$t ==="; \
		./$(TSAN_BIN)/litmus_runner $$t || exit 1; \
	done

clean:
	rm -rf $(BUILD_DIR)

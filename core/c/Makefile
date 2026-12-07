CC       ?= gcc
CFLAGS   ?= -O2 -std=c11 -Wall -Wextra -Werror -pthread -D_GNU_SOURCE
ASAN_FLAGS = -O1 -g -fno-omit-frame-pointer -fsanitize=address,undefined
TSAN_FLAGS = -O1 -g -fno-omit-frame-pointer -fsanitize=thread

CORE_SRCS = weft.c fanout.c fanout_hp.c frame_cursor.c fanout_simd.c
CORE_HDRS = weft.h fanout.h fanout_hp.h frame_cursor.h fanout_simd.h weft_hist.h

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

build: litmus_runner fanout_test fanout_hp_test fanout_simd_test weft_hist_test

weft_bench: weft.c weft.h weft_bench.c
	$(CC) $(CFLAGS) -o $@ weft.c weft_bench.c

bench: weft_bench
	./weft_bench

litmus_runner: $(CORE_SRCS) $(CORE_HDRS) litmus_runner.c
	$(CC) $(CFLAGS) -o $@ $(CORE_SRCS) litmus_runner.c

fanout_test: $(CORE_SRCS) $(CORE_HDRS) fanout_test.c
	$(CC) $(CFLAGS) -o $@ $(CORE_SRCS) fanout_test.c

fanout_hp_test: $(CORE_SRCS) $(CORE_HDRS) fanout_hp_test.c
	$(CC) $(CFLAGS) -o $@ $(CORE_SRCS) fanout_hp_test.c

weft_hist_test: $(CORE_HDRS) weft_hist_test.c
	$(CC) $(CFLAGS) -o $@ weft_hist_test.c

fanout_simd_test: $(CORE_SRCS) $(CORE_HDRS) fanout_simd_test.c
	$(CC) $(CFLAGS) -o $@ $(CORE_SRCS) fanout_simd_test.c

test: build
	./fanout_test
	./fanout_hp_test
	./fanout_simd_test
	./weft_hist_test
	@for t in $(LITMUS_TESTS); do \
		echo "=== $$t ==="; \
		./litmus_runner $$t || exit 1; \
	done

test-asan: $(CORE_SRCS) $(CORE_HDRS) litmus_runner.c fanout_test.c fanout_hp_test.c fanout_simd_test.c weft_hist_test.c
	$(CC) $(CFLAGS) $(ASAN_FLAGS) -o fanout_test_asan $(CORE_SRCS) fanout_test.c
	$(CC) $(CFLAGS) $(ASAN_FLAGS) -o fanout_hp_test_asan $(CORE_SRCS) fanout_hp_test.c
	$(CC) $(CFLAGS) $(ASAN_FLAGS) -o fanout_simd_test_asan $(CORE_SRCS) fanout_simd_test.c
	$(CC) $(CFLAGS) $(ASAN_FLAGS) -o weft_hist_test_asan weft_hist_test.c
	$(CC) $(CFLAGS) $(ASAN_FLAGS) -o litmus_runner_asan $(CORE_SRCS) litmus_runner.c
	./fanout_test_asan
	./fanout_hp_test_asan
	./fanout_simd_test_asan
	./weft_hist_test_asan
	@for t in $(TSAN_LITMUS) L8-envelope L12-canary-corruption L13-claim-retry; do \
		echo "=== ASan/UBSan $$t ==="; \
		./litmus_runner_asan $$t || exit 1; \
	done

test-tsan: $(CORE_SRCS) $(CORE_HDRS) litmus_runner.c fanout_test.c fanout_hp_test.c
	$(CC) $(CFLAGS) $(TSAN_FLAGS) -o fanout_test_tsan $(CORE_SRCS) fanout_test.c
	$(CC) $(CFLAGS) $(TSAN_FLAGS) -o fanout_hp_test_tsan $(CORE_SRCS) fanout_hp_test.c
	$(CC) $(CFLAGS) $(TSAN_FLAGS) -o litmus_runner_tsan $(CORE_SRCS) litmus_runner.c
	./fanout_test_tsan
	./fanout_hp_test_tsan
	@for t in $(TSAN_LITMUS); do \
		echo "=== TSan $$t ==="; \
		./litmus_runner_tsan $$t || exit 1; \
	done

clean:
	rm -f litmus_runner fanout_test fanout_hp_test fanout_simd_test weft_hist_test weft_bench \
	      litmus_runner_asan fanout_test_asan fanout_hp_test_asan fanout_simd_test_asan weft_hist_test_asan \
	      litmus_runner_tsan fanout_test_tsan fanout_hp_test_tsan

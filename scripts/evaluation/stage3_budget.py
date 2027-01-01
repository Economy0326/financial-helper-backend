"""Offline admission checks for the approved 20-edition evaluation (integer nano-USD)."""
CAP = 1_812_841_000
INITIAL = 80_100_000
FOLLOW = 74_100_000
SESSION = INITIAL + FOLLOW


def admits(case, *, spent, pending, unknown, counts, creates, follows, follow=False):
    if not 1 <= case <= 24 or min(spent, pending, unknown, counts, creates, follows) < 0:
        return False
    if unknown or follows > 8 or creates > counts:
        return False
    if follow:
        # Only this session's two unsent follow-up slots may already be held.
        if not 13 <= case <= 20 or follows >= 8 or pending != FOLLOW:
            return False
        left = 24 - case
        required = pending + left * INITIAL + (FOLLOW if left else 0)
    else:
        if pending:
            return False
        left = (12 if case <= 12 else 24) - case
        required = SESSION + left * INITIAL
    # Keep both types of calls available for all still-unstarted initial cases.
    needed_calls = 2 + 2 * (24 - case)
    return spent + required <= CAP and max(counts, creates) + needed_calls <= 64


def boundaries():
    base = dict(spent=0, pending=0, unknown=0, counts=0, creates=0, follows=0)
    def test(expected, case, **changes):
        assert admits(case, **(base | changes)) == expected
    for case in (1, 13):
        test(True, case, spent=CAP-1_035_300_000)
        test(False, case, spent=CAP-1_035_300_000+1)
    test(True, 24, spent=CAP-SESSION, counts=62, creates=62)
    test(False, 24, spent=CAP-SESSION+1)
    test(False, 24, counts=63)
    test(False, 24, counts=62, creates=63)
    test(False, 1, unknown=1)
    test(False, 1, pending=1)
    follow = dict(follow=True, pending=FOLLOW)
    limit = CAP - (FOLLOW + 11*INITIAL + FOLLOW)
    test(True, 13, spent=limit, **follow)
    test(False, 13, spent=limit+1, **follow)
    test(False, 12, **follow)
    test(False, 21, **follow)
    test(False, 20, follows=8, **follow)
    test(False, 20, follow=True)
    test(False, 20, unknown=1, **follow)
    test(False, 20, counts=55, **follow)
    print("PASS: both batches, one nano-USD boundaries, full reservation, unknown/held costs, count/create and follow-up limits")


if __name__ == "__main__":
    boundaries()

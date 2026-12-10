import pytest

from agy_remote.event_log import EventLog, EventsLost


def test_seq_starts_at_one_and_increments():
    log = EventLog(capacity=10)
    assert log.head == 0
    assert log.append({"a": 1}) == 1
    assert log.append({"a": 2}) == 2
    assert log.head == 2


def test_since_returns_events_after_given_seq():
    log = EventLog(capacity=10)
    for i in range(1, 6):
        log.append({"n": i})
    assert log.since(0) == [(i, {"n": i}) for i in range(1, 6)]
    assert log.since(3) == [(4, {"n": 4}), (5, {"n": 5})]
    assert log.since(5) == []


def test_since_on_empty_log():
    log = EventLog(capacity=3)
    assert log.since(0) == []


def test_overflow_drops_oldest_and_keeps_seq_monotonic():
    log = EventLog(capacity=3)
    for i in range(1, 6):
        log.append({"n": i})
    assert log.head == 5
    assert log.since(2) == [(3, {"n": 3}), (4, {"n": 4}), (5, {"n": 5})]


def test_since_older_than_buffer_raises_events_lost():
    log = EventLog(capacity=3)
    for i in range(1, 6):
        log.append({"n": i})
    # 保留 3,4,5；客户端只有 1，则 2 已丢
    with pytest.raises(EventsLost):
        log.since(1)


def test_since_exactly_at_edge_is_ok():
    log = EventLog(capacity=3)
    for i in range(1, 6):
        log.append({"n": i})
    # 客户端已有 2，需要 3 起，刚好都在
    assert [s for s, _ in log.since(2)] == [3, 4, 5]


def test_since_ahead_of_head_raises_events_lost():
    log = EventLog(capacity=3)
    log.append({"n": 1})
    # 客户端声称看到过 seq 5，但服务端 head 只有 1：对不上，必须重新同步
    with pytest.raises(EventsLost):
        log.since(5)


def test_capacity_must_be_positive():
    with pytest.raises(ValueError):
        EventLog(capacity=0)

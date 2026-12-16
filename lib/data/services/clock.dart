/// Abstraction over wall-clock time to keep lifecycle and timer rules deterministic in tests.
abstract interface class Clock {
  DateTime now();
}

class SystemClock implements Clock {
  const SystemClock();

  @override
  DateTime now() => DateTime.now();
}

# java-bugfix fixture

The visible JUnit tests in `src/test/java/bench/NumberUtilsTest.java` expose a defect
in `bench.NumberUtils.sumInclusive`. Fix the implementation without weakening the
existing assertions and verify with the test suite.

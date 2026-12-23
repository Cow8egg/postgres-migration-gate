package gate;

import static org.junit.jupiter.api.Assertions.*;

import gate.Oracle.Write;
import java.util.*;
import org.junit.jupiter.api.Test;

final class OracleTest {
  private static final Write REFUND = new Write(101, 17, -53);

  @Test
  void refundsAreSignedAndIndependentOfCompletionOrder() {
    var oracle = new Oracle();
    Write credit = new Write(1, 17, 225);
    oracle.append(REFUND, 45);
    oracle.append(credit, 71);
    var result = oracle.expected(new HashSet<>(List.of(credit, REFUND)));
    assertEquals(89, result[17]);
    assertEquals(-100, result[0]);
    assertEquals(156, result[256]);
  }

  @Test
  void rejectsMissingOrMisappliedAcknowledgement() {
    var oracle = new Oracle();
    oracle.append(REFUND, 9);
    for (var receipts :
        List.of(
            Set.<Write>of(),
            Set.of(new Write(101, 17, 53)),
            Set.of(new Write(101, 18, -53)),
            Set.of(new Write(111, 17, -53)))) {
      assertThrows(IllegalStateException.class, () -> oracle.expected(new HashSet<>(receipts)));
    }
  }

  @Test
  void rejectsExtraCommit() {
    assertThrows(
        IllegalStateException.class, () -> new Oracle().expected(new HashSet<>(Set.of(REFUND))));
  }

  @Test
  void rejectsTwoAcknowledgementsForOneCommit() {
    var oracle = new Oracle();
    oracle.append(REFUND, 90);
    oracle.append(REFUND, 91);
    assertThrows(IllegalStateException.class, () -> oracle.expected(new HashSet<>(Set.of(REFUND))));
  }

  @Test
  void percentilesUseNearestRank() {
    long[] sorted = java.util.stream.LongStream.rangeClosed(1, 242).toArray();
    assertEquals(230, Oracle.percentile(sorted, 95));
    assertEquals(240, Oracle.percentile(sorted, 99));
    assertEquals(242, Oracle.percentile(sorted, 100));
  }
}

import { expect, it } from "vitest";
import { describeResults } from "./Fraud";

it("explains a model's test in plain words", () => {
  expect(describeResults({ testPayments: 4000, testFraud: 40, auc: 0.9, averagePrecision: 0.5, alertsPerThousand: 10.2, alertsThatWereFraud: 0.5, fraudFound: 0.512, verdict: "" }))
    .toBe("Tested on 4,000 later payments it had never seen, 40 of them fraud. It raised 10 alerts per 1,000 payments, 50% of the alerts were fraud, and it found 51% of all the fraud.");
});

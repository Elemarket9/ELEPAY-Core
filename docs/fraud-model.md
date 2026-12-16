# Fraud model

A model that learns what fraud looks like from this platform's own payments and points similar ones out to the risk team. It works from records of payments that already happened. **Nothing in the payment path calls it, so it cannot refuse, delay or break a payment.** Only the rules and people do that.

It starts with nothing learned. There is no built-in model and no made-up data.

## How it is used

1. **Judge.** Risk and Compliance opens **Fraud** in the ops console and marks payments as fraud or genuine, from the waiting list or by reference. A payment that went through and nobody questioned for 45 days counts as genuine. A stopped payment nobody judged is left out.
2. **Train.** From 100 fraud and 2,000 genuine payments, **Train a new model** becomes available. It learns from the oldest 60%, decides when to stop on the next 20%, and is tested on the newest 20%, which it has never seen.
3. **Pass or fail.** It passes only if it ranks fraud clearly better than guessing (AUC 0.75 or more), better than looking at the amount alone, better than the model in use, and at least one of its alerts is real fraud. The result is shown in words and kept.
4. **Switch on.** Risk asks, an administrator approves. An earlier model can be brought back the same way. Switching off is immediate and needs no approval.
5. **Alerts.** Every minute it scores new payments and raises an alert for about one in a hundred (more if fraud is more common than that, up to five), with the three things that counted most.

## What it looks at

Behaviour only: amounts, how often and how fast money moves, whether payer and receiver are new to each other, how many different payers a receiver suddenly has, time of day, and earlier confirmed fraud. It never uses names, phone numbers, places or anything about who a person is. Each payment is described only by what was known before it happened.

## Keep in mind

- It is only as good as the judgements. Marking guesses teaches it guesses.
- It learns from the payments people looked at, so it can miss new kinds of fraud. Mark missed fraud by reference when a customer reports it.
- Train again every few months, and whenever a new kind of fraud appears.
- Payments recorded before V112 have no receiver and are not used.
- `elepay.risk.fraud-model.interval-ms` sets how often it looks (default 60000).

The learner is `com.elepay.risk.BoostedTrees`: gradient-boosted decision trees in plain Java, with no outside service or library.

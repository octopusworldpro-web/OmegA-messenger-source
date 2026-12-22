# Humanizer timing configuration

Humanizer is middleware. It is not automatically enabled merely because OmegA-FCA is installed. The caller must enable it and provide the relevant command-detection and timing options.

## Timing options

The bot integration maps its configuration to FCA options as follows:

- `humanizer.delayMs` → `reactDelayMs`
- `humanizer.cooldownMs` → `cooldownMs`

These options have different responsibilities:

- **delayMs / reactDelayMs** controls the configured reaction delay before command middleware continues.
- **cooldownMs** enforces minimum spacing between accepted command events on the same thread.

The effective wait is governed by the configured delay and any remaining per-thread cooldown. For example, a 1,200 ms delay with a 5,000 ms cooldown can wait up to the remaining cooldown when the previous command was recent.

## Defaults and updates

The documented FCA fallback defaults are 3,000 ms for reaction delay and 5,500 ms for cooldown when the caller omits those options. Explicit caller values take precedence. Calling the Humanizer option setter again replaces the supplied runtime timing values.

Always confirm defaults against the current Humanizer implementation before changing them.

## Regression coverage

The relevant regression suite is `test/humanizer.test.cjs`. Run it through `npm test` after changing Humanizer behavior. The test suite should verify both independent timing controls and runtime option replacement.

Humanizer timing is not a guarantee of delivery timing: event-loop load, queue scheduling and transport availability can affect when a message is actually sent.

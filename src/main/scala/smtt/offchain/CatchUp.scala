package smtt.offchain

/** The bound of each wait of [[SmttClient]] for a provider's view of the UTxOs to catch up with
  * the ledger, as Blockfrost's does some time after it reports a transaction confirmed: at most
  * `attempts` reads of the view, the first at once, the next after a pause of `firstDelayMs` that
  * doubles after each read, up to `maxDelayMs`. The defaults wait up to about 40 s, two blocks of
  * preprod or mainnet; over the emulator, whose view never lags, the first read ends each wait.
  */
final case class CatchUp(attempts: Int = 10, firstDelayMs: Long = 250L, maxDelayMs: Long = 8000L)

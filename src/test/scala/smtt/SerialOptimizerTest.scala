package smtt

import java.util.concurrent.Executors

import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.compiler.Options
import scalus.testing.kit.Party.Alice
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import scalus.uplc.transform.Optimizer
import smtt.example.RamContract
import smtt.example.accounts.AccountsContract
import smtt.example.certificates.CertificatesContract
import smtt.example.names.NamesContract
import smtt.example.onchain.{RamParams, RamValidator}
import smtt.example.registry.RegistryContract
import smtt.example.voucher.VoucherContract

class SerialOptimizerTest extends AnyFunSuite:
  private given Options = Options.release

  /** Applies a fresh compile of the example contract, wrapped by `wrap`, to one parameter set
    * alone, then to 32 more on 16 threads at once. Returns the length of the optimizer's log after
    * the first application and after the last: the optimizer clears its log at the start of a
    * run, so run one at a time they are equal, and two runs at once mix their lines.
    */
  private def logLines(
      wrap: PlutusV3[Data => Data => Unit] => PlutusV3[Data => Data => Unit]
  ): (Int, Int) =
    val compiled = wrap(PlutusV3.compile(RamValidator.validate)).withErrorTraces
    def hashOf(i: Int) =
      val policy = ByteString.fromArray(Array.fill(28)(i.toByte))
      compiled(RamParams(policy, PubKeyHash(Alice.addrKeyHash)).toData).script.scriptHash
    val _ = hashOf(0)
    val one = compiled.optimizer.logs.size
    val pool = Executors.newFixedThreadPool(16)
    try
      given ExecutionContext = ExecutionContext.fromExecutor(pool)
      val hashes = (1 to 32).map(i => Future(hashOf(i))).map(Await.result(_, Duration.Inf))
      assert(hashes.distinct.size == 32)
      (one, compiled.optimizer.logs.size)
    finally pool.shutdown()

  test("applications of one compiled contract built on many threads at once run one at a time") {
    val (first, last) = logLines(SerialOptimizer.serial)
    assert(last == first, s"the log holds $last lines, one run logs $first")
  }

  test("every compiled contract of the library runs its optimizer serially") {
    val compiled = Seq(
      IndexContract.compiled,
      MinterContract.compiled,
      RamContract.compiled,
      AccountsContract.compiled,
      CertificatesContract.compiled,
      NamesContract.compiled,
      RegistryContract.compiled,
      VoucherContract.compiled
    )
    def serial(o: Optimizer) = o match
      case _: SerialOptimizer => true
      case _                  => false
    assert(compiled.forall(c => serial(c.optimizer) && serial(c.withErrorTraces.optimizer)))
  }

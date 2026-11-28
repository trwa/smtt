# The voucher example on preprod

One run of `PreprodVoucherIT` (`task it:preprod`) on 2026-11-27, against the preprod testnet through Blockfrost: a
`Tombstone` family with threshold 4 whose App is the voucher treasury, funded with 20 test ADA, five vouchers of 3 test
ADA redeemed, one of them redeemed again past the client's check and refused by the chain, one receipt reclaimed, and
every voucher looked up by asset. The authority key was generated for the run. The beneficiary of every voucher is the
funded address, which also sponsors each transaction, so the payments come back to it as outputs tagged with the
voucher's address. The run took 3 minutes (20:33 to 20:36, the test's own clock: 2 minutes 57 seconds) and the funded
address lost 20.66 test ADA (20,660,981 lovelace) between the start and the last lookup, before the refused attempt.
That figure is the net of everything the run did: the 20 ADA sent to the treasury, less the 15 paid back to the same
address, plus the ADA still locked in the treasury's stake registration, the intervals and the receipts, plus the fees.
The log does not break it down further.

Policy id of the family, the one the test prints, which is the policy id of the family's Minter (the policy of its
tags, the hash of the Minter script applied to the family's parameters):
[`3dca63d0bf7342a484cd7533fa7776e49a5e99ca756324d554973fed`](https://preprod.cardanoscan.io/tokenPolicy/3dca63d0bf7342a484cd7533fa7776e49a5e99ca756324d554973fed)

Index's policy id is not printed. The refusal below dumps the interval UTxO it spends, which sits at the script
credential `2a7e1eafa819aabdb82b3f6d107a009418f52e63840d882d75991e11` and holds two boundary tokens under the policy of
the same hash; that is Index's id as far as the dump shows, not a value the test prints.

| Step | Role | Transaction |
| --- | --- | --- |
| 1 | Init: the root interval of the family, and the registration of the treasury's stake credential | [`8671a0d2`](https://preprod.cardanoscan.io/transaction/8671a0d246eafd2327332f5cd48a41ed359e89a6572cd0b773b940f3d3064737) |
| 2 | Fund: 20 test ADA to the treasury, with its inline datum | [`f2f7e940`](https://preprod.cardanoscan.io/transaction/f2f7e9407d72babfe889647ec7a6f4d031a479153856f873f30caf4d98a045d5) |
| 3 | Redeem voucher 1: pays 3 ADA, mints its receipt to the treasury | [`a38576db`](https://preprod.cardanoscan.io/transaction/a38576db53a8a549d984d842d11b42cbdc376ffecf8a4691761d561ef0ba48fe) |
| 4 | Redeem voucher 2 | [`c417014a`](https://preprod.cardanoscan.io/transaction/c417014a984bab0030fa4099dce56c99748ff2b41165ab5b9c2e4dd35d3dc2f9) |
| 5 | Redeem voucher 3 | [`765c2941`](https://preprod.cardanoscan.io/transaction/765c2941a2c2504910e5ef6782ea058ee065c25eb677c2e8dad6b52a6ce1263a) |
| 6 | Redeem voucher 4: the root interval's pool is now full | [`ab273066`](https://preprod.cardanoscan.io/transaction/ab2730660e62036454b2db7b35cf50fdb26a2e1ecbe3884ab5fee99fd03cbd78) |
| 7 | Split: the full root interval cut in two, before the fifth add | [`67d39346`](https://preprod.cardanoscan.io/transaction/67d39346f2a7d145f3ae1c5811311c5594ed722723a5dbd29494cbd35637b526) |
| 8 | Redeem voucher 5, into one half | [`8bb34885`](https://preprod.cardanoscan.io/transaction/8bb34885a141fdc506287b33c977dbe8d747aff974f3a2cb5841a6f1ee66fbf3) |
| 9 | Reclaim voucher 3: burns its receipt, pays the receipt's ADA to the beneficiary in an output tagged with its address | [`912588b1`](https://preprod.cardanoscan.io/transaction/912588b183c33e91793ca5a33356d6d73125a34a6bc875a1bbcab70053c7c23b) |

Redeeming voucher 2 again through the client, and voucher 3 after its reclaim, gave `AddressTaken` before anything
was built: the client saw the address in its interval's pool. To show that the chain refuses it too, the run then built
the same redemption of voucher 2 directly, without that check and without running the scripts, and submitted it
(transaction `ce65e99fe877c3e87f6171720121674bdca0db99e1bc62e3852252b7cfafe6c4`, never on chain). The node refused it in
phase two with a script error (`CekError`, the script reached `error`). The refusal carries the failing script's bytes,
and the Plutus V3 hash of those bytes (blake2b-224 of the byte `0x03` followed by the script bytes as the refusal prints them) is
`3dca63d0bf7342a484cd7533fa7776e49a5e99ca756324d554973fed`, the policy id above, so the script that refused it is the
family's Minter. The refusal also names that hash as the script hash of the `MintingScript` it evaluated. The log does
not say which of Minter's checks failed. Since the node evaluates the scripts before it accepts a transaction, the
refusal took no collateral: the funded address held 9,914,771,525 lovelace before and after the attempt.

The lookups at the end found the receipts of vouchers 1, 2, 4 and 5 at the treasury, with their datums, and nothing for
voucher 3 or for a voucher never issued.

The log's last line reports `splits 2` against one split transaction in the table. The test counts every transaction
of the run that mints under Index, and Init does too: it mints the two root boundaries under Index. The count is Init
plus the one real split, so the family was split once. The test's assertion that at least one split happened is
satisfied by Init alone and does not by itself prove a split; the split in the table is the transaction that does.

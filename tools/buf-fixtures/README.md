# The Buf gate's fixtures

These schemas exist so that the breaking-change gate can be *shown* to catch
the changes it claims to catch, and to let the safe one through.

The gate compares the contract in `proto/` against the contract on the
default branch. While the contract is still empty (`#3755` writes it), that
comparison has nothing to say — and a gate that has never been seen to fail
is a gate nobody can trust to fail when it matters.

So the rules are exercised here, against schemas that exist to be broken:

| Fixture                        | What it is                                        | The gate must |
|--------------------------------|---------------------------------------------------|---------------|
| `baseline`                     | the schema every variant starts from               | —             |
| `variants/safe-additive`       | a new field with a new number                      | pass          |
| `variants/field-number-reuse`  | field 2 with another name and another type         | fail          |
| `variants/wire-incompatible-type` | field 2 with another type                       | fail          |
| `variants/unreserved-removal`  | field 3 deleted, its number and name not reserved  | fail          |
| `variants/field-number-reserved-removal` | field 3 deleted, only its number reserved  | fail          |
| `variants/reserved-removal`    | field 3 deleted, its number AND its name reserved  | pass          |
| `variants/enum-unreserved-removal` | enum value `KIND_BLOB` deleted, neither its number nor its name reserved | fail          |
| `variants/enum-number-reserved-removal` | enum value `KIND_BLOB` deleted, only its number reserved | fail          |
| `variants/enum-reserved-removal` | enum value `KIND_BLOB` deleted, its number AND its name reserved | pass          |

The enum rows exist because the reservation rules come in two halves: a number
and a name. `WIRE` carries the number half (`ENUM_VALUE_NO_DELETE_UNLESS_NUMBER_RESERVED`)
and the project adds the name half
(`ENUM_VALUE_NO_DELETE_UNLESS_NAME_RESERVED`); the matrix shows both halves
bite, and shows that a value deleted with both reserved is the safe shape.

The field rows say the same thing about a field, and the half-reserved row is
the one that proves the name half is in force. `WIRE` carries the number half
(`FIELD_NO_DELETE_UNLESS_NUMBER_RESERVED`) and the project adds the name half
(`FIELD_NO_DELETE_UNLESS_NAME_RESERVED`). In
`variants/field-number-reserved-removal` the number IS reserved and the name
is NOT, so the number half is satisfied and only the name half can forbid the
change — and Buf forbids it. The row is what says the name rule is in force:
without it, that fixture would pass. The matching enum row is
`variants/enum-number-reserved-removal`.

The verdicts come from the rules the repository itself declares: the gate
runs Buf in the repository, so Buf reads the repository's `buf.yaml`, and not
its own defaults. Removing `FIELD_NO_DELETE_UNLESS_NAME_RESERVED` from
`buf.yaml` makes `variants/field-number-reserved-removal` pass, and the gate
fails on it.

`scripts/check-buf-breaking.py` runs exactly this matrix, with the same Buf
binary and the same rules the real gate uses. It is a test of the gate, not a
second implementation of it: every verdict in the table above is Buf's.

The fixture package is `buf.fixture.v1` and not `sync.v1` on purpose. A
fixture that shared the contract's package would look like part of the
contract, and the next reader would not know which files are the contract.

# S39 execution isolation

S39 execution isolation intersects the existing extension signature/trust gate before classloader
creation or reuse. It is keyed by package ID regardless of feature kind. A private copy cannot use a
shared grant; no existing trust preferences are changed. The future coordinator must not create an
installer session unless enrollment returned true.

Durable per-package records bind an operation, package, positive version, artifact digest and the
complete expected current signer set. Records and pending markers never authorize execution,
including records carrying the old serialized grant state. Reconciliation only records matching
shared standalone installed facts. Explicit consent for those exact modern current signers creates
a process-local lease and a durable grant, both only after all ledger I/O and lock cleanup succeed
(see "Risk 2 revision" below). Historical or legacy certificates cannot substitute for the current set.

Mutations serialize across store instances and processes, use bounded no-follow reads, restricted
private modes, atomic record replacement and per-package pending markers. A failed transition does
not publish a new lease, even when final marker synchronization and restoration both fail. Before
an enrollment succeeds, failures must not be followed by an installer session.

JVM tests use the production barrier and extracted production gate with controlled platform
objects and real temporary filesystem state. They do not establish Android behavior. Android
filesystem, fsync, runtime, PackageInstaller and integrated loader compilation remain NOT_VERIFIED;
production installation must stay independently disabled pending its separate security gate.

## Risk 2 revision (2026-12-29): durable, signature-bound execution grant

Until this revision, explicit execution consent lived only in a process-local lease, so every process
death (a reboot, the system reclaiming memory, an app update) left each catalog-installed extension
denied until the user consented again, and the interface could only ask again for the last install
operation. That broke background library updates, which run in processes the user never sees, and it
trained users to accept the consent dialog by reflex, which weakens the protection it exists for.

The grant is now persisted, without loosening what it authorizes:

- **Storage.** A separate per-package `<sha256(package)>.grant` file next to the record, in the same
  private, no-follow, atomically replaced directory. The record itself stays DENY: a grant is written
  only after the record transition is durable, and a grant whose own write fails is removed again, so
  a failed transition still leaves no authority.
- **Cryptographic binding.** The grant holds an HMAC-SHA256 tag, under a random 32-byte key in the same
  private directory (`grant.key`), over the operation, package name, version code, complete current
  signer set, artifact digest and the package's install stamp (`PackageInfo.lastUpdateTime`, which every
  install, update and reinstall changes). A record carrying the old serialized grant state, an edited or
  copied grant, or a missing key verifies as no grant.
- **Read-only revalidation.** The barrier recomputes the tag on every check against the installed
  package's live facts. The check writes nothing and syncs nothing; it only takes the shared file lock.
- **Automatic revocation.** A different current signer set, another version code, a private copy or a
  reinstalled binary (new install stamp) no longer matches and is denied. Uninstalling the package
  deletes its grant (the record stays and keeps the package managed and denied), an update re-enrolls
  and deletes it, and an explicit revocation deletes it before removing the lease.

What this does not protect against: the key lives in app-private storage, so anything that can already
write this app's private files can also mint a grant. The binding prevents reuse of a grant for any
other package, signer, version or binary, and its transfer to another installation; it is not a
defence against a compromised app sandbox. Android Keystore can hold the key in a later revision.
Extensions granted before this revision carry no grant file and need consent once more.

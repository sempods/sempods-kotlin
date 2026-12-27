# Pod management client

[Client family](../sempods-client/README.md) · [Grant management](../sempods-server/docs/auth/service-clients.md#managing-grants)

Use `org.sempods:sempods-pod-management-client` in an owner console: it lists the grants people,
apps and services hold on each context of a pod, withdraws a direct one, sets the grants a person
holds on one (`setPerson`), and revokes an app on every context (`revokeApp`, `revokeDelegation`).

**It speaks the sempods reference implementation's own routes**, `{pod}/_system/auth/grants…`, and
nothing a pod is required to offer: the specification leaves an owner's grant management to
implementations ([sempods-spec#137](https://github.com/sempods/sempods-spec/issues/137)). A program
that talks to any pod depends on `sempods-client` alone.

For [management of all areas](../sempods-server/docs/auth/oauth.md#managing-all-areas), add
`authority=manage-areas` to the console's authorization request. Add `scope=offline_access` to
suggest a longer connection. The owner can approve `{pod}/_system/contexts#manage**` without
sharing any content. For a single subtree, the owner selects "Manage this area" under Advanced in
the ordinary data dialog.

Construct `SempodsPodGrants` with the console's access token. The console can list, withdraw
and set [grants within its reach](../sempods-server/docs/auth/service-clients.md#managing-grants).

<!-- doc-example: consumer-probe/pod-management/src/test/java/org/sempods/probe/management/PodManagementFromJavaTest.java#construct -->
```java
grants = new SempodsPodGrants(new SempodsSession(pod, SempodsRequestAuth.bearer(token)), client);
```

Withdraw each person's direct grants on a context:

<!-- doc-example: consumer-probe/pod-management/src/test/java/org/sempods/probe/management/PodManagementFromJavaTest.java#withdraw-direct -->
```java
SempodsContextHolders holders = grants.holders(contextIri).getBody();
for (SempodsGrantPerson person : holders.getPeople()) {
  if (person.getGrants().stream().anyMatch(SempodsReachingGrant::isDirect)) {
    grants.withdrawPerson(contextIri, person.getWebId());
  }
}
```

A person reached only through a subtree grant on an ancestor (`read**`, `write**` or `manage**`) is
withdrawn on that ancestor. `SempodsReachingGrant.getPermission()` names one of the five grant
permissions; `getPermissions()` on a holder is what it can do. None implies another: to let a person
read and edit, set `READ` and `WRITE`. `getReachesData()` tells a holder that reads or writes the
context from one that only manages it, as the counts' `getManagers()` does.
[SempodsPodGrants](src/main/kotlin/org/sempods/management/SempodsPodGrants.kt) owns the operations,
their answers and what is safe to send again; the
[Java consumer test](../consumer-probe/pod-management/src/test/java/org/sempods/probe/management/PodManagementFromJavaTest.java)
has the complete setup.

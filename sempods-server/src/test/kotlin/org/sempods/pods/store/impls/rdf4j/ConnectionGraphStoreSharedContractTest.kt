package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore

/** The graph store contract against [ConnectionGraphStore] over one `MemoryStore` that holds every pod. */
class ConnectionGraphStoreSharedContractTest : SharedRepositoryContractTest(SailRepository(MemoryStore()).apply { init() })

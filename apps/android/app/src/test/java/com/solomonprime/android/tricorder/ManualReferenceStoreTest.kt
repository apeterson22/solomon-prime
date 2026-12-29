package com.solomonprime.android.tricorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualReferenceStoreTest {
  @Test
  fun savesAndReloadsOnlyExplicitReferencePoints() {
    var stored: String? = null
    val store = ManualReferenceStore(read = { stored }, write = { stored = it; true })
    val drafts = listOf(
      ManualReferenceDraft("Phone A", "0", "-2.5", "1.25", "0.1"),
      ManualReferenceDraft(),
      ManualReferenceDraft("Phone C", "3", "4", "5", "0.2"),
    )
    assertTrue(store.save(drafts))
    val reloaded = ManualReferenceStore(read = { stored }, write = { false })
    assertEquals(ManualReference("Phone A", 0.0, -2.5, 1.25, 0.1), reloaded.state.value.references[0])
    assertEquals(null, reloaded.state.value.references[1])
    assertEquals(ManualReference("Phone C", 3.0, 4.0, 5.0, 0.2), reloaded.state.value.references[2])
  }

  @Test
  fun rejectsIncompleteNonFiniteAndZeroUncertaintyWithoutWriting() {
    var writes = 0
    val store = ManualReferenceStore(read = { null }, write = { writes++; true })
    val empty = ManualReferenceDraft()
    for (invalid in listOf(
      ManualReferenceDraft("Phone A", "1", "", "2", "0.1"),
      ManualReferenceDraft("Phone A", "NaN", "1", "2", "0.1"),
      ManualReferenceDraft("Phone A", "1", "2", "3", "0"),
      ManualReferenceDraft("", "1", "2", "3", "0.1"),
    )) {
      assertFalse(store.save(listOf(invalid, empty, empty)))
    }
    assertEquals(0, writes)
    assertEquals(List(3) { null }, store.state.value.references)
  }

  @Test
  fun preservesUnreadableDataAndFailedWrites() {
    var writes = 0
    val corrupt = ManualReferenceStore(read = { "{bad" }, write = { writes++; true })
    assertTrue(corrupt.state.value.storageError)
    assertFalse(corrupt.save(List(3) { ManualReferenceDraft() }))
    assertEquals(0, writes)

    val unavailable = ManualReferenceStore(read = { null }, write = { false })
    assertFalse(unavailable.save(listOf(ManualReferenceDraft("Phone A", "1", "2", "3", "1"), ManualReferenceDraft(), ManualReferenceDraft())))
    assertEquals(List(3) { null }, unavailable.state.value.references)
  }
}

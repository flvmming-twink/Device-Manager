package ru.misis.devicemanager.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudWritePolicyTest {
    @Test fun competingOfflineCreateDoesNotUpdateTheWinningDocument() {
        val winnerToken = "editor-one-token"
        val loserToken = "editor-two-token"

        assertTrue(cloudWriteConflicts(
            remoteExists = true,
            createOnly = true,
            creationToken = loserToken,
            expectedToken = loserToken,
            remoteToken = winnerToken,
        ))
    }

    @Test fun createRetryWithItsOwnTokenCanUpdateTheWinningDocument() {
        assertFalse(cloudWriteConflicts(
            remoteExists = true,
            createOnly = true,
            creationToken = "same-create",
            expectedToken = "same-create",
            remoteToken = "same-create",
        ))
    }

    @Test fun linkedUpdateRequiresTheTokenFromItsCloudDocument() {
        assertFalse(cloudWriteConflicts(true, false, "token-a", "token-a", "token-a"))
        assertTrue(cloudWriteConflicts(true, false, "token-b", "token-b", "token-a"))
    }

    @Test fun firstPublicationToAnEmptyDocumentIsAllowed() {
        assertFalse(cloudWriteConflicts(false, true, "new-token", "new-token", null))
    }

    @Test fun createOnlyWriteConflictsWithAnExistingLegacyDocument() {
        assertTrue(cloudWriteConflicts(true, true, "new-token", "new-token", null))
    }

    @Test fun legacyLinkedDocumentWithoutTokenCanBeUpdated() {
        assertFalse(cloudWriteConflicts(true, false, "upgrade-token", "upgrade-token", null))
    }
}

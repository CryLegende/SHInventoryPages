package org.Cry_Legende.sHInventoryPages.history;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RestoreDialogTest {

    @Test
    void justificationsAreCleaned() {
        assertEquals("bug de vente", RestoreDialog.clean("  bug \u00a7cde vente "));
        assertEquals("", RestoreDialog.clean("  \n\t "));
        assertEquals("", RestoreDialog.clean(null));
    }
}

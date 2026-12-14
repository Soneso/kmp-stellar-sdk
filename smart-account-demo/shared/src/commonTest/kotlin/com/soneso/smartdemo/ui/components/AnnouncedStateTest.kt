package com.soneso.smartdemo.ui.components

import kotlin.test.Test
import kotlin.test.assertEquals

class AnnouncedStateTest {

    @Test
    fun anOptionsNameCarriesWhetherItIsSelected() {
        assertEquals("XLM (Native), selected", selectionName("XLM (Native)", selected = true))
        assertEquals("Demo Token (DEMO), not selected", selectionName("Demo Token (DEMO)", selected = false))
    }

    @Test
    fun aCheckBoxsNameCarriesWhetherItIsChecked() {
        assertEquals("Auto-deploy after passkey registration, checked", checkName("Auto-deploy after passkey registration", true))
        assertEquals("Auto-deploy after passkey registration, not checked", checkName("Auto-deploy after passkey registration", false))
    }
}

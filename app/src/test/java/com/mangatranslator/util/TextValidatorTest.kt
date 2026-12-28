package com.mangatranslator.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextValidatorTest {

    @Test
    fun isValidForJapanese_acceptsSixDotEllipsisDialogue() {
        assertTrue("......でも must be valid", TextValidator.isValidForJapanese("......でも"))
        assertTrue("......なんか must be valid", TextValidator.isValidForJapanese("......なんか"))
        assertTrue("……でも must be valid", TextValidator.isValidForJapanese("……でも"))
        assertTrue("え～～～～～～ must be valid", TextValidator.isValidForJapanese("え〜〜〜〜〜〜"))
    }

    @Test
    fun isValidForJapanese_stillRejectsPurePunctuationAndAllowsRepeatedChars() {
        assertFalse("Pure dots must still be rejected", TextValidator.isValidForJapanese("......"))
        assertFalse("Pure ellipsis must still be rejected", TextValidator.isValidForJapanese("……"))
        assertTrue("Repeated kana must now be accepted", TextValidator.isValidForJapanese("ああああああ"))
        assertTrue("Repeated laughs must now be accepted", TextValidator.isValidForJapanese("はははははは"))
        assertTrue("Repeated letters must now be accepted", TextValidator.isValid("noooooo"))
    }
}

package com.local.ttsreader.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VietnameseTextNormalizerTest {

    @Test
    fun normalize_readsContextualRomanNumerals_withoutTouchingStandaloneLetters() {
        assertEquals("Chương bốn: Bóng tối", VietnameseTextNormalizer.normalize("Chương IV: Bóng tối"))
        assertEquals("Thế kỷ mười chín", VietnameseTextNormalizer.normalize("Thế kỷ XIX"))
        assertEquals("Phần mười hai", VietnameseTextNormalizer.normalize("Phần XII"))
        assertEquals("Vua Hùng", VietnameseTextNormalizer.normalize("Vua Hùng"))
        assertEquals("Tôi là I và anh là V.", VietnameseTextNormalizer.normalize("Tôi là I và anh là V."))
    }

    @Test
    fun normalize_readsDatesOnlyWithFullFormatOrDateCue_preservingFractions() {
        assertEquals(
            "mười lăm tháng tám năm một nghìn chín trăm bốn mươi lăm",
            VietnameseTextNormalizer.normalize("15/8/1945")
        )
        assertEquals(
            "ngày hai mươi tháng mười một",
            VietnameseTextNormalizer.normalize("ngày 20/11")
        )
        val fractionOut = VietnameseTextNormalizer.normalize("Còn 1/2 chiếc bánh và 3/4 cốc nước.")
        assertFalse("Fraction should not be read as month: $fractionOut", fractionOut.contains("tháng"))
    }

    @Test
    fun normalize_readsTimesCurrencyPercentUnitsRangesAndAbbreviations() {
        assertEquals("tám giờ ba mươi", VietnameseTextNormalizer.normalize("8h30"))
        assertEquals("mười bốn giờ mười lăm", VietnameseTextNormalizer.normalize("14g15"))
        assertEquals("chín giờ ba mươi", VietnameseTextNormalizer.normalize("9:30"))
        assertEquals("tám giờ", VietnameseTextNormalizer.normalize("8h"))

        assertEquals("một trăm nghìn đồng", VietnameseTextNormalizer.normalize("100.000đ"))
        assertEquals("năm mươi đô la", VietnameseTextNormalizer.normalize("50$"))
        assertEquals("mười hai phẩy năm phần trăm", VietnameseTextNormalizer.normalize("12,5%"))
        assertEquals("mười ki lô mét", VietnameseTextNormalizer.normalize("10km"))
        assertEquals("ba mươi bảy độ xê", VietnameseTextNormalizer.normalize("37°C"))
        assertEquals("từ mười đến mười lăm ngày", VietnameseTextNormalizer.normalize("từ 10-15 ngày"))

        assertEquals(
            "Bác sĩ Lan ở Thành phố Hồ Chí Minh, Nhà xuất bản Trẻ, vân vân",
            VietnameseTextNormalizer.normalize("BS. Lan ở TP.HCM, NXB Trẻ, v.v.")
        )
    }

    @Test
    fun normalize_readsVietnameseNumbersWithProperRules() {
        assertEquals("không", VietnameseTextNormalizer.normalize("0"))
        assertEquals("mười lăm", VietnameseTextNormalizer.normalize("15"))
        assertEquals("hai mươi mốt", VietnameseTextNormalizer.normalize("21"))
        assertEquals("hai mươi tư", VietnameseTextNormalizer.normalize("24"))
        assertEquals("một trăm linh năm", VietnameseTextNormalizer.normalize("105"))
        assertEquals("một nghìn năm trăm", VietnameseTextNormalizer.normalize("1.500"))
        assertEquals("một nghìn không trăm linh năm", VietnameseTextNormalizer.normalize("1.005"))
        assertEquals("ba phẩy năm", VietnameseTextNormalizer.normalize("3,5"))
        assertEquals("hai triệu năm trăm nghìn", VietnameseTextNormalizer.normalize("2.500.000"))
        assertTrue(VietnameseTextNormalizer.normalize("-5").contains("âm năm"))
    }
}

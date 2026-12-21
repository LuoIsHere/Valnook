package dev.valnook.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TimeZoneCatalogTest {
    private val sampleEntries = listOf(
        TimeZoneEntry(
            id = "Asia/Shanghai",
            regionCode = "CN",
            regionName = "中国",
            regionNameEn = "China",
            city = "上海",
            cityEn = "Shanghai",
            genericName = "中国标准时间",
            genericNameEn = "China Standard Time",
            offsetSeconds = 8 * 3600,
        ),
        TimeZoneEntry(
            id = "Asia/Urumqi",
            regionCode = "CN",
            regionName = "中国",
            regionNameEn = "China",
            city = "乌鲁木齐",
            cityEn = "Urumqi",
            genericName = "新疆时间",
            genericNameEn = "Urumqi Time",
            offsetSeconds = 6 * 3600,
        ),
        TimeZoneEntry(
            id = "Asia/Tokyo",
            regionCode = "JP",
            regionName = "日本",
            regionNameEn = "Japan",
            city = "东京",
            cityEn = "Tokyo",
            genericName = "日本标准时间",
            genericNameEn = "Japan Standard Time",
            offsetSeconds = 9 * 3600,
        ),
        TimeZoneEntry(
            id = "America/New_York",
            regionCode = "US",
            regionName = "美国",
            regionNameEn = "United States",
            city = "纽约",
            cityEn = "New York",
            genericName = "北美东部时间",
            genericNameEn = "Eastern Time",
            offsetSeconds = -5 * 3600,
        ),
        TimeZoneEntry(
            id = "Pacific/Honolulu",
            regionCode = "US",
            regionName = "美国",
            regionNameEn = "United States",
            city = "檀香山",
            cityEn = "Honolulu",
            genericName = "夏威夷-阿留申标准时间",
            genericNameEn = "Hawaii-Aleutian Standard Time",
            offsetSeconds = -10 * 3600,
        ),
        TimeZoneEntry(
            id = "Asia/Kolkata",
            regionCode = "IN",
            regionName = "印度",
            regionNameEn = "India",
            city = "加尔各答",
            cityEn = "Kolkata",
            genericName = "印度标准时间",
            genericNameEn = "India Standard Time",
            offsetSeconds = 5 * 3600 + 30 * 60,
        ),
    )

    private val directory = TimeZoneDirectory(sampleEntries, Locale.SIMPLIFIED_CHINESE)

    @Test
    fun groups_by_region_and_sorts_zones_by_offset_then_city() {
        val us = directory.regions.first { it.code == "US" }
        assertEquals(listOf("Pacific/Honolulu", "America/New_York"), us.zones.map { it.id })
        assertEquals("UTC−10:00 至 UTC−05:00", us.offsetRangeText(chinese = true))
        assertEquals("UTC−10:00 to UTC−05:00", us.offsetRangeText(chinese = false))

        val jp = directory.regions.first { it.code == "JP" }
        assertEquals("UTC+09:00", jp.offsetRangeText(chinese = true))
    }

    @Test
    fun searches_by_city_iana_and_offset() {
        assertEquals(listOf("Asia/Shanghai"), directory.search("上海").map { it.id })
        assertEquals(listOf("Asia/Shanghai"), directory.search("Asia/Shanghai").map { it.id })
        assertEquals(listOf("Asia/Shanghai"), directory.search("shanghai").map { it.id })
        assertEquals(listOf("Asia/Shanghai"), directory.search("UTC+8").map { it.id })
        assertEquals(listOf("Asia/Shanghai"), directory.search("+08:00").map { it.id })
        assertEquals(listOf("Asia/Kolkata"), directory.search("+05:30").map { it.id })
        assertEquals(listOf("America/New_York"), directory.search("UTC-5").map { it.id })
        assertTrue(directory.search("不存在的时区").isEmpty())
    }
}

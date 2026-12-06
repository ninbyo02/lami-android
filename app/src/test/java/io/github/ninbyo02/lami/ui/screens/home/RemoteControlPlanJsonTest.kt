package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertThrows
import org.junit.Test

class RemoteControlPlanJsonTest {
    @Test fun validJsonEscapesNumbersLiteralsAndIndependentObjectScopesAreAccepted() {
        listOf(
            """{"a":1,"nested":{"a":2},"list":[{"a":3},true,false,null]}""",
            """{"escapes":"\"\\\/\b\f\n\r\t\u0041\u3042","values":[0,-0,1,-1,0.5,1e3,1E-3,-1.25e+10]}""",
            " \t\r\n{\"question\":\"確認しますか？\"}\r\n",
            """{"\u0074ool":"list_\u0064evices","arguments":{}}""",
        ).forEach(::validateRemoteControlPlanJson)
    }

    @Test fun duplicateDecodedKeysAndNonRfcSyntaxAreRejectedRegardlessOfPlatformParser() {
        listOf(
            """{"a":1,"a":2}""", """{"a":1,"\u0061":2}""",
            """{"nested":{"operation_id":"one","operation_id":"two"}}""",
            "{'a':1}", "{a:1}", "{\"a\":1,}", "[1,]", "/*comment*/{}", "{}//comment",
            "{\"n\":NaN}", "{\"n\":Infinity}", "{\"n\":undefined}", "{\"n\":+1}",
            "{\"n\":01}", "{\"n\":-.1}", "{\"n\":1.}", "{\"n\":1e}", "{\"n\":1e+}",
            """{"a":"\q"}""", """{"a":"\uZZZZ"}""", """{"a":"\u１２３４"}""",
            "{\"a\":\"unterminated}", "{\"a\":\"raw\nnewline\"}", "{}{}", "[] true", "\u00a0{}",
        ).forEach { source ->
            assertThrows(source, IllegalArgumentException::class.java) { validateRemoteControlPlanJson(source) }
        }
    }

    @Test fun inputLengthAndNestingAreBoundedBeforeObjectDeserialization() {
        val prefix = "{\"question\":\""
        val suffix = "\"}"
        validateRemoteControlPlanJson(prefix + "a".repeat(16_384 - prefix.length - suffix.length) + suffix)
        assertThrows(IllegalArgumentException::class.java) {
            validateRemoteControlPlanJson(prefix + "a".repeat(16_385 - prefix.length - suffix.length) + suffix)
        }
        validateRemoteControlPlanJson("[".repeat(16) + "0" + "]".repeat(16))
        assertThrows(IllegalArgumentException::class.java) { validateRemoteControlPlanJson("[".repeat(17) + "0" + "]".repeat(17)) }
    }
}

package app.renkan.source

import app.renkan.library.storage.AccountToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ServerKeyTest {
    @Test
    fun aKeyIsKeptWithItsAccount() {
        val key = ServerKey("key-1!~", AccountToken.random())
        assertEquals(key, ServerKey.decode(key.encode()))
    }

    @Test
    fun aKeyKeptBeforeAccountsHadTokensIsTheLegacyAccount() {
        assertEquals(ServerKey("key-1!~", AccountToken.Legacy), ServerKey.decode("key-1!~"))
    }

    @Test
    fun textThatIsNeitherIsNoKey() {
        val token = AccountToken.random()
        for (text in listOf("", "renkan key 2\n${token.value}\n", "renkan key 2\nsigned_out\nkey", "renkan key 3\n${token.value}\nkey", "a\nb", "renkan key 2\n${token.value}")) {
            assertNull(ServerKey.decode(text), text)
        }
    }

    @Test
    fun textOfAKeyNamesNoKey() = assertFalse("key-1" in ServerKey("key-1", AccountToken.Legacy).toString())
}

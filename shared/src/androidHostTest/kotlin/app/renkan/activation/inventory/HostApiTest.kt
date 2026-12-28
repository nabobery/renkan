package app.renkan.activation.inventory

import kotlin.test.Test
import kotlin.test.assertEquals

class HostApiTest {
    private val host = HostApi()

    @Test
    fun arrayOwnersInheritPublicObjectMethods() {
        fun array(member: String) = host.classify(Reference("[Ljava/lang/String;", member))
        assertEquals("JDK", array("hashCode()I"))
        assertEquals("JDK", array("equals(Ljava/lang/Object;)Z"))
        assertEquals("JDK", array("getClass()Ljava/lang/Class;"))
        assertEquals("JDK", array("clone()Ljava/lang/Object;"))
        assertEquals("Missing member", array("absent()V"))
        assertEquals("Missing member", array("finalize()V"))
        assertEquals("Missing member", array("<init>()V"))
    }

    @Test
    fun onlySignaturePolymorphicMethodsAcceptCallSiteDescriptors() {
        fun handle(owner: String, member: String) = host.classify(Reference("java/lang/invoke/$owner", member))
        assertEquals("JDK", handle("MethodHandle", "invokeExact()Ljava/lang/String;"))
        assertEquals("JDK", handle("MethodHandle", "invoke(IJ)V"))
        assertEquals("JDK", handle("VarHandle", "get(Ljava/lang/Object;)I"))
        assertEquals("JDK", handle("VarHandle", "set(Ljava/lang/Object;I)V"))
        assertEquals("Missing member", handle("MethodHandle", "type()I"))
        assertEquals("Missing member", handle("VarHandle", "getAndInvent()I"))
    }

    @Test
    fun staticMethodsAreInheritedFromClassesButNotInterfaces() {
        val factory = "of()Ljava/util/List;"
        assertEquals("Missing member", host.classify(Reference("java/util/ArrayList", factory)))
        assertEquals("JDK", host.classify(Reference("java/util/List", factory)))
        assertEquals("JDK", host.classify(Reference("java/io/FilterInputStream", "nullInputStream()Ljava/io/InputStream;")))
    }

    @Test
    fun interfaceOwnersInheritOnlyPublicObjectMethods() {
        fun list(member: String) = host.classify(Reference("java/util/List", member))
        assertEquals("JDK", list("hashCode()I"))
        assertEquals("JDK", list("getClass()Ljava/lang/Class;"))
        assertEquals("Missing member", list("clone()Ljava/lang/Object;"))
        assertEquals("Missing member", list("finalize()V"))
        assertEquals("JDK", host.classify(Reference("java/util/ArrayList", "clone()Ljava/lang/Object;")))
    }
}

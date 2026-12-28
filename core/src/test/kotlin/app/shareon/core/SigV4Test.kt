package app.shareon.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Examples from the AWS S3 documentation, "Signature Calculations for the Authorization Header". */
class SigV4Test {

    /** Assertions compare against the Spanish texts: pin the UI language. */
    @Before fun spanish() { L.es = true }
    private val ak = "AKIAIOSFODNN7EXAMPLE"
    private val sk = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"
    private val empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    private fun sig(a: String) = a.substringAfter("Signature=")

    @Test fun getObject() {
        val a = SigV4.authorization("GET", "/test.txt", "", mapOf(
            "host" to "examplebucket.s3.amazonaws.com", "range" to "bytes=0-9",
            "x-amz-content-sha256" to empty, "x-amz-date" to "20130524T000000Z"), empty, ak, sk, "us-east-1", "20130524T000000Z")
        assertEquals("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41", sig(a))
        assertTrue(a.contains("SignedHeaders=host;range;x-amz-content-sha256;x-amz-date"))
    }

    @Test fun putObject() {
        val payload = "44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072"
        val a = SigV4.authorization("PUT", "/" + S3Session.awsEncode("test\$file.text", true), "", mapOf(
            "date" to "Fri, 24 May 2013 00:00:00 GMT", "host" to "examplebucket.s3.amazonaws.com",
            "x-amz-content-sha256" to payload, "x-amz-date" to "20130524T000000Z", "x-amz-storage-class" to "REDUCED_REDUNDANCY"),
            payload, ak, sk, "us-east-1", "20130524T000000Z")
        assertEquals("98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd", sig(a))
    }

    @Test fun listObjects() {
        val a = SigV4.authorization("GET", "/", "max-keys=2&prefix=J", mapOf(
            "host" to "examplebucket.s3.amazonaws.com", "x-amz-content-sha256" to empty, "x-amz-date" to "20130524T000000Z"),
            empty, ak, sk, "us-east-1", "20130524T000000Z")
        assertEquals("34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7", sig(a))
    }

    @Test fun regionFromEndpoint() {
        assertEquals("eu-west-1", S3Session.regionOf("s3.eu-west-1.amazonaws.com"))
        assertEquals("us-east-1", S3Session.regionOf("s3.amazonaws.com"))
        assertEquals("us-east-1", S3Session.regionOf("minio.local"))
        assertEquals("a%20b/c%C3%B1~", S3Session.awsEncode("a b/cñ~", true))
    }
}

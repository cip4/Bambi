/*
 * The CIP4 Software License, Version 1.0
 */
package org.cip4.bambi.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.Source;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import javax.xml.transform.stream.StreamSource;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.cip4.bambi.BambiTestCaseBase;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.xml.sax.InputSource;

import net.sf.saxon.TransformerFactoryImpl;
import net.sf.saxon.lib.FeatureKeys;

public class XSLTSecurityTest extends BambiTestCaseBase
{
	private static final Log log = LogFactory.getLog(XSLTSecurityTest.class);
	private static final String ENTITY_EXPANSION_LIMIT_VALUE = "32";
	private static final String TOTAL_ENTITY_SIZE_LIMIT_VALUE = "64";
	private static final String SAXON_OPTIMIZATION_LEVEL_NO_TAIL_CALLS = "0";

	private Path rootDir;
	private Path outsideDir;
	private SecureStylesheetURIResolver resolver;
	private String baseSystemId;

	@Override
	@Before
	public void setUp() throws Exception
	{
		super.setUp();
		rootDir = Files.createTempDirectory("bambi-xslt-root-");
		outsideDir = Files.createTempDirectory("bambi-xslt-outside-");
		resolver = new SecureStylesheetURIResolver(rootDir.toFile());
		baseSystemId = rootDir.resolve("main.xsl").toUri().toString();
	}

	@Override
	@After
	public void tearDown() throws Exception
	{
		deleteTree(rootDir);
		deleteTree(outsideDir);
	}

	/**
	 * Attack vector: external entity in stylesheet DOCTYPE that attempts to read
	 * local files.
	 * Expected: stylesheet compilation fails with a security-related error.
	 */
	@Test
	public void testXXEExternalEntity_Blocked() throws Exception
	{
		final Path secret = outsideDir.resolve("secret.txt");
		Files.writeString(secret, "TOP_SECRET");

		final String xsl = "<?xml version=\"1.0\"?>" + "<!DOCTYPE xsl:stylesheet [<!ENTITY xxe SYSTEM \"" + secret.toUri() + "\">]>"
				+ "<xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
				+ "<xsl:template match=\"/\"><out>&xxe;</out></xsl:template>" + "</xsl:stylesheet>";

		final Exception ex = assertThrows(Exception.class, () -> compileStylesheet(xsl));
		logBlockedAttempt("XXE external entity", ex);
		assertMessageContains(ex, "outside allowed directory");
	}

	/**
	 * Attack vector: entity expansion payload ("billion laughs" style).
	 * Expected: secure processing blocks or limits expansion.
	 */
	@Test
	public void testXXEEntityExpansion_Blocked()
	{
		final String xsl = "<?xml version=\"1.0\"?>" + "<xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
				+ "<xsl:template match=\"/\"><out><xsl:value-of select=\"/root\"/></out></xsl:template>" + "</xsl:stylesheet>";
		final String xml = "<?xml version=\"1.0\"?>" + "<!DOCTYPE root [" + "<!ENTITY e0 \"x\">" + "<!ENTITY e1 \"" + repeat("&e0;", 10) + "\">"
				+ "<!ENTITY e2 \"" + repeat("&e1;", 10) + "\">" + "<!ENTITY e3 \"" + repeat("&e2;", 10) + "\">" + "<!ENTITY e4 \"" + repeat("&e3;", 10) + "\">"
				+ "<!ENTITY e5 \"" + repeat("&e4;", 10) + "\">" + "<!ENTITY e6 \"" + repeat("&e5;", 10) + "\">" + "]>" + "<root>&e6;</root>";

		final Exception ex = assertThrows(Exception.class, () -> transform(xsl, secureXmlSource(xml)));
		logBlockedAttempt("XXE entity expansion", ex);
		assertMessageContains(ex, "entity", "expansion", "limit");
	}

	/**
	 * Attack vector: include/import path uses ../ to escape allowed root.
	 * Expected: resolver blocks with outside-directory error.
	 */
	@Test
	public void testDirectoryTraversalParentDir_Blocked()
	{
		final Exception ex = assertThrows(Exception.class, () -> resolver.resolve("../outside.xsl", baseSystemId));
		logBlockedAttempt("Directory traversal ../", ex);
		assertMessageContains(ex, "outside allowed directory", "blocked");
	}

	/**
	 * Attack vector: include/import path uses absolute file URI outside allowed root.
	 * Expected: resolver blocks absolute-path escape.
	 */
	@Test
	public void testDirectoryTraversalAbsolutePath_Blocked() throws Exception
	{
		final Path abs = outsideDir.resolve("absolute-escape.xsl");
		Files.writeString(abs, "<xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\"/>");

		final Exception ex = assertThrows(Exception.class, () -> resolver.resolve(abs.toUri().toString(), baseSystemId));
		logBlockedAttempt("Directory traversal absolute path", ex);
		assertMessageContains(ex, "outside allowed directory", "blocked");
	}

	/**
	 * Attack vector: symlink inside allowed root points to file outside root.
	 * Expected: canonical path check detects escape and blocks access.
	 */
	@Test
	public void testDirectoryTraversalSymlink_Blocked() throws Exception
	{
		final Path outsideXsl = outsideDir.resolve("outside.xsl");
		Files.writeString(outsideXsl, "<xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\"/>");

		final Path linkInRoot = rootDir.resolve("escape-link.xsl");
		try
		{
			Files.createSymbolicLink(linkInRoot, outsideXsl);
		}
		catch (final UnsupportedOperationException | SecurityException x)
		{
			Assume.assumeTrue("Symlinks not supported in this test environment: " + x.getMessage(), false);
		}
		catch (final Exception x)
		{
			Assume.assumeTrue("Symlink creation denied in this test environment: " + x.getMessage(), false);
		}

		final Exception ex = assertThrows(Exception.class, () -> resolver.resolve("escape-link.xsl", baseSystemId));
		logBlockedAttempt("Directory traversal symlink", ex);
		assertMessageContains(ex, "outside allowed directory", "blocked");
	}

	/**
	 * Positive case: base systemId may point to a symlinked root path (for example
	 * macOS temp aliases).
	 * Expected: include inside allowed root is still permitted after real-path
	 * verification.
	 */
	@Test
	public void testLegitimateRequestAllowed_WithSymlinkBasePath() throws Exception
	{
		final Path include = rootDir.resolve("safe-include.xsl");
		Files.writeString(include, "<?xml version=\"1.0\"?><xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
				+ "<xsl:template name=\"included\">safe</xsl:template></xsl:stylesheet>");

		final Path symlinkParent = Files.createTempDirectory("bambi-xslt-base-link-parent-");
		final Path symlinkRoot = symlinkParent.resolve("root-link");
		try
		{
			Files.createSymbolicLink(symlinkRoot, rootDir);
		}
		catch (final UnsupportedOperationException | SecurityException x)
		{
			deleteTree(symlinkParent);
			Assume.assumeTrue("Symlinks not supported in this test environment: " + x.getMessage(), false);
		}
		catch (final IOException x)
		{
			deleteTree(symlinkParent);
			Assume.assumeTrue("Symlink creation denied in this test environment: " + x.getMessage(), false);
		}

		try
		{
			baseSystemId = symlinkRoot.resolve("main.xsl").toUri().toString();
			final String mainXsl = "<?xml version=\"1.0\"?>"
					+ "<xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
					+ "<xsl:include href=\"safe-include.xsl\"/>"
					+ "<xsl:template match=\"/\"><out><xsl:call-template name=\"included\"/></out></xsl:template>" + "</xsl:stylesheet>";

			final String output = transform(mainXsl, "<root/>");
			assertTrue("Expected successful transform with symlink base path, got: " + output, output.contains("<out>safe</out>"));
			assertEquals("Successful transform should not contain error marker", -1, output.toLowerCase().indexOf("error"));
		}
		finally
		{
			deleteTree(symlinkParent);
		}
	}

	/**
	 * Attack vector: XSLT include/import points to remote attacker-controlled URL.
	 * Expected: only file:// scheme is allowed; http:// must be blocked.
	 */
	@Test
	public void testXSLTInjection_Blocked()
	{
		final Exception ex = assertThrows(Exception.class, () -> resolver.resolve("http://attacker.example/payload.xsl", baseSystemId));
		logBlockedAttempt("XSLT injection via remote scheme", ex);
		assertMessageContains(ex, "non-file scheme", "blocked");
	}

	/**
	 * Attack vector: href contains null-byte payload to break path parsing.
	 * Expected: URI resolution fails safely and access is denied.
	 */
	@Test
	public void testNullByteInjection_Blocked()
	{
		final Exception ex = assertThrows(Exception.class, () -> resolver.resolve("safe.xsl\u0000../outside.xsl", baseSystemId));
		logBlockedAttempt("Null-byte injection", ex);
		assertMessageContains(ex, "illegal character");
	}

	/**
	 * Attack vector: recursive template intended for CPU/resource exhaustion.
	 * Expected: transform fails quickly instead of running indefinitely.
	 */
	@Test(timeout = 5000)
	public void testMaliciousXSLTInfiniteRecursion_Blocked()
	{
		final String recursiveXsl = "<?xml version=\"1.0\"?>" + "<xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
				+ "<xsl:template match=\"/\"><xsl:call-template name=\"loop\"/></xsl:template>"
				+ "<xsl:template name=\"loop\"><xsl:call-template name=\"loop\"/><xsl:text>x</xsl:text></xsl:template>" + "</xsl:stylesheet>";

		final Exception ex = assertThrows(Exception.class, () -> transform(recursiveXsl, "<root/>"));
		logBlockedAttempt("Malicious recursive XSLT", ex);
		assertMessageContains(ex, "Too many nested template or function calls");
	}

	/**
	 * Positive case: normal include inside allowed root remains functional.
	 * Expected: resolver permits include and transform succeeds.
	 */
	@Test
	public void testLegitimateRequestAllowed() throws Exception
	{
		final Path include = rootDir.resolve("safe-include.xsl");
		Files.writeString(include, "<?xml version=\"1.0\"?><xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
				+ "<xsl:template name=\"included\">safe</xsl:template></xsl:stylesheet>");

		final String mainXsl = "<?xml version=\"1.0\"?>" + "<xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
				+ "<xsl:include href=\"safe-include.xsl\"/>" + "<xsl:template match=\"/\"><out><xsl:call-template name=\"included\"/></out></xsl:template>"
				+ "</xsl:stylesheet>";

		final String output = transform(mainXsl, "<root/>");
		assertTrue("Expected successful transform with in-root include, got: " + output, output.contains("<out>safe</out>"));
		assertEquals("Successful transform should not contain error marker", -1, output.toLowerCase().indexOf("error"));
	}

	private void compileStylesheet(final String xsl) throws Exception
	{
		final TransformerFactory factory = newSecureFactory();
		factory.newTransformer(new StreamSource(new StringReader(xsl), baseSystemId));
	}

	private String transform(final String xsl, final String xml) throws Exception
	{
		return transform(xsl, new StreamSource(new StringReader(xml)));
	}

	private String transform(final String xsl, final Source xmlSource) throws Exception
	{
		final TransformerFactory factory = newSecureFactory();
		final Transformer transformer = factory.newTransformer(new StreamSource(new StringReader(xsl), baseSystemId));
		final StringWriter writer = new StringWriter();
		transformer.transform(xmlSource, new StreamResult(writer));
		return writer.toString();
	}

	private Source secureXmlSource(final String xml) throws Exception
	{
		final DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
		dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
		dbf.setAttribute("http://www.oracle.com/xml/jaxp/properties/entityExpansionLimit", ENTITY_EXPANSION_LIMIT_VALUE);
		dbf.setAttribute("http://www.oracle.com/xml/jaxp/properties/totalEntitySizeLimit", TOTAL_ENTITY_SIZE_LIMIT_VALUE);
		dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
		dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
		return new DOMSource(dbf.newDocumentBuilder().parse(new InputSource(new StringReader(xml))));
	}

	private TransformerFactory newSecureFactory() throws Exception
	{
		final TransformerFactory factory = new TransformerFactoryImpl();
		factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
		factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
		factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
		factory.setAttribute(FeatureKeys.OPTIMIZATION_LEVEL, SAXON_OPTIMIZATION_LEVEL_NO_TAIL_CALLS);
		factory.setURIResolver(resolver);
		return factory;
	}

	private String repeat(final String value, final int count)
	{
		final StringBuilder sb = new StringBuilder(value.length() * count);
		for (int i = 0; i < count; i++)
		{
			sb.append(value);
		}
		return sb.toString();
	}

	private void logBlockedAttempt(final String attack, final Exception ex)
	{
		log.info("Blocked XSLT attack [" + attack + "]: " + summarizeException(ex));
	}

	private String summarizeException(final Throwable t)
	{
		if (t == null)
		{
			return "null";
		}
		final StringBuilder sb = new StringBuilder();
		Throwable current = t;
		int depth = 0;
		while (current != null && depth < 3)
		{
			if (depth > 0)
			{
				sb.append(" | caused by: ");
			}
			sb.append(current.getClass().getSimpleName()).append(": ").append(current.getMessage());
			current = current.getCause();
			depth++;
		}
		return sb.toString();
	}

	private void assertMessageContains(final Exception ex, final String... expectedFragments)
	{
		final String msg = summarizeException(ex).toLowerCase();
		for (final String fragment : expectedFragments)
		{
			assertTrue("Expected fragment '" + fragment + "' in message: " + msg, msg.contains(fragment.toLowerCase()));
		}
	}

	private void deleteTree(final Path path) throws Exception
	{
		if (path == null || !Files.exists(path))
		{
			return;
		}
		final List<Path> paths;
		try (Stream<Path> walk = Files.walk(path))
		{
			paths = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
		}
		for (final Path current : paths)
		{
			Files.deleteIfExists(current);
		}
	}
}

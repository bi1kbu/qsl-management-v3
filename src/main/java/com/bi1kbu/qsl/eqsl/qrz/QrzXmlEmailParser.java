package com.bi1kbu.qsl.eqsl.qrz;

import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.ACCESS_RESTRICTED;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.INVALID_RESPONSE;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.LOGIN_REQUIRED;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.REMOTE_ERROR;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

/** Parses a supplied lookup response; performs no authentication, network request or recipient selection. */
public final class QrzXmlEmailParser {
    public static final int MAX_XML_CHARS = 262_144;
    private static final String NAMESPACE = "http://www.qrz.com";

    public QrzEmailCandidates parse(String expectedCallsign, String xml) {
        if (expectedCallsign == null || expectedCallsign.isBlank()) {
            throw new IllegalArgumentException("The requested callsign is required");
        }
        Element root = root(xml);
        Element session = single(root, "Session", true);
        checkSession(session);
        Element callsign = single(root, "Callsign", true);
        String actualCallsign = text(single(callsign, "call", true));
        if (!actualCallsign.strip().equalsIgnoreCase(expectedCallsign.strip())) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        var candidates = new QrzEmailParsing();
        Element email = single(callsign, "email", false);
        String message = text(single(session, "Message", false)).strip();
        boolean limited = "non-subscriber".equalsIgnoreCase(text(single(session, "SubExp", false)).strip())
            || message.toLowerCase(Locale.ROOT).contains("subscription");
        if (email != null && !text(email).isBlank()) {
            String original = text(email);
            String address = QrzEmailParsing.mailbox(original);
            candidates.add(address, new QrzEmailCandidates.Evidence(
                QrzEmailCandidates.Location.XML_EMAIL_FIELD, "Callsign/email", original,
                "call: " + actualCallsign + "\nemail: " + original));
        } else if (limited) {
            throw new QrzEmailParseException(ACCESS_RESTRICTED);
        }
        List<String> notices = new ArrayList<>();
        if (!message.isEmpty()) {
            notices.add(QrzEmailParsing.excerpt(message, 0));
        }
        if (limited) {
            notices.add("QRZ indicated limited subscription access");
        }
        return candidates.result(QrzEmailCandidates.Source.OFFICIAL_XML, notices);
    }

    static Element session(String xml) { return single(root(xml), "Session", true); }

    private static Element root(String xml) {
        QrzEmailParsing.input(xml, MAX_XML_CHARS);
        Element root = document(xml);
        // The official 1.34 examples omit xmlns; 1.27 documents the www.qrz.com namespace.
        boolean documentedNamespace = NAMESPACE.equals(root.getNamespaceURI())
            || root.getNamespaceURI() == null && "1.34".equals(root.getAttribute("version"));
        if (!"QRZDatabase".equals(root.getLocalName()) || !documentedNamespace) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        return root;
    }

    static void checkSession(Element session) {
        String error = text(single(session, "Error", false)).strip().toLowerCase(Locale.ROOT);
        if (!error.isEmpty()) {
            if (error.equals("session timeout") || error.equals("invalid session key")
                || error.equals("password incorrect")) {
                throw new QrzEmailParseException(LOGIN_REQUIRED);
            }
            if (error.equals("connection refused")) {
                throw new QrzEmailParseException(ACCESS_RESTRICTED);
            }
            throw new QrzEmailParseException(REMOTE_ERROR);
        }
        if (text(single(session, "Key", false)).isBlank()) {
            throw new QrzEmailParseException(LOGIN_REQUIRED);
        }
    }

    private static Element document(String xml) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setAttribute("http://www.oracle.com/xml/jaxp/properties/maxElementDepth", "64");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> {
                throw new SAXException("External XML entities are not supported");
            });
            builder.setErrorHandler(new DefaultHandler() {
                @Override
                public void error(SAXParseException error) throws SAXException {
                    throw error;
                }

                @Override
                public void fatalError(SAXParseException error) throws SAXException {
                    throw error;
                }
            });
            return builder.parse(new InputSource(new StringReader(xml))).getDocumentElement();
        } catch (ParserConfigurationException error) {
            throw new IllegalStateException("Secure QRZ XML parser is unavailable");
        } catch (SAXException | IOException error) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
    }

    static Element single(Element parent, String name, boolean required) {
        List<Element> matches = new ArrayList<>();
        var children = parent.getChildNodes();
        for (int index = 0; index < children.getLength(); index++) {
            if (children.item(index) instanceof Element child && name.equals(child.getLocalName())) {
                if (!Objects.equals(parent.getNamespaceURI(), child.getNamespaceURI())) {
                    throw new QrzEmailParseException(INVALID_RESPONSE);
                }
                matches.add(child);
            }
        }
        if (matches.size() > 1 || required && matches.isEmpty()) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        return matches.isEmpty() ? null : matches.getFirst();
    }

    static String text(Element element) {
        if (element == null) {
            return "";
        }
        var children = element.getChildNodes();
        for (int index = 0; index < children.getLength(); index++) {
            if (children.item(index) instanceof Element) {
                throw new QrzEmailParseException(INVALID_RESPONSE);
            }
        }
        return element.getTextContent();
    }
}

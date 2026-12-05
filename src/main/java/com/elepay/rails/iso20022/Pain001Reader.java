package com.elepay.rails.iso20022;

import com.elepay.common.ApiException;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Reads ISO 20022 pain.001 (customer credit transfer initiation) files from payroll and ERP systems into
 * payout instructions (interoperability gap P-2).
 *
 * <p>Safe by construction: DTDs and external entities are refused (no XXE), files are size-capped, amounts
 * must be exact to the pesewa, and declared control totals must match the transactions.
 *
 * <p>Destination conventions:
 * <ul>
 *   <li>Bank account: {@code CdtrAcct/Id/Othr/Id} (or {@code IBAN}); receiving bank in
 *       {@code CdtrAgt/FinInstnId/ClrSysMmbId/MmbId} (GhIPSS bank code) or {@code BICFI}.</li>
 *   <li>Mobile money wallet: {@code CdtrAcct/Id/Othr/SchmeNm/Prtry} = {@code MSISDN} (or {@code MOMO}), the
 *       phone number in {@code Othr/Id}, and the network ({@code mtn}, {@code telecel}, {@code airteltigo})
 *       in {@code CdtrAgt/FinInstnId/ClrSysMmbId/MmbId}.</li>
 * </ul>
 */
public final class Pain001Reader {
    public static final int MAX_BYTES = 2 * 1024 * 1024;

    public record Instruction(String endToEndId, long amountPesewas, String type, String network,
                              String accountNumber, String accountName, String remittance) {}

    public record File(String messageId, List<Instruction> instructions) {}

    private Pain001Reader() {}

    public static File read(String xml) {
        if (xml == null || xml.isBlank()) throw invalid("The pain.001 file is empty");
        byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw invalid("The pain.001 file is larger than 2 MB; split it into batches");
        Document doc = parse(bytes);
        Element root = doc.getDocumentElement();
        String ns = root.getNamespaceURI();
        if (ns == null || !ns.startsWith("urn:iso:std:iso:20022:tech:xsd:pain.001.")) {
            throw invalid("Not an ISO 20022 pain.001 document");
        }
        String messageId = text(first(root, "GrpHdr"), "MsgId");
        List<Instruction> out = new ArrayList<>();
        BigDecimal sum = BigDecimal.ZERO;
        for (Element tx : all(root, "CdtTrfTxInf")) {
            Instruction i = instruction(tx);
            out.add(i);
            sum = sum.add(BigDecimal.valueOf(i.amountPesewas(), 2));
        }
        if (out.isEmpty()) throw invalid("The pain.001 file has no credit transfers");
        Element header = first(root, "GrpHdr");
        String declaredCount = text(header, "NbOfTxs");
        if (declaredCount != null && !declaredCount.equals(String.valueOf(out.size()))) {
            throw invalid("NbOfTxs is " + declaredCount + " but the file has " + out.size() + " transfers");
        }
        String declaredSum = text(header, "CtrlSum");
        if (declaredSum != null && new BigDecimal(declaredSum).compareTo(sum) != 0) {
            throw invalid("CtrlSum is " + declaredSum + " but the transfers add up to " + sum.toPlainString());
        }
        return new File(messageId, List.copyOf(out));
    }

    private static Instruction instruction(Element tx) {
        String e2e = text(first(tx, "PmtId"), "EndToEndId");
        if (e2e == null || e2e.isBlank() || "NOTPROVIDED".equalsIgnoreCase(e2e)) {
            throw invalid("Every transfer needs a unique EndToEndId (it becomes the payout reference)");
        }
        if (e2e.length() > 64) throw invalid("EndToEndId " + e2e + " is longer than 64 characters");
        Element amt = first(tx, "InstdAmt");
        if (amt == null) throw invalid("Transfer " + e2e + " has no InstdAmt");
        if (!"GHS".equals(amt.getAttribute("Ccy"))) {
            throw invalid("Transfer " + e2e + " is in " + amt.getAttribute("Ccy") + "; only GHS is supported");
        }
        long pesewas;
        try {
            pesewas = new BigDecimal(amt.getTextContent().trim()).movePointRight(2).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw invalid("Transfer " + e2e + " amount must be a GHS amount with at most 2 decimals");
        }
        if (pesewas <= 0) throw invalid("Transfer " + e2e + " amount must be positive");

        String name = text(first(tx, "Cdtr"), "Nm");
        if (name == null || name.isBlank()) throw invalid("Transfer " + e2e + " has no creditor name (Cdtr/Nm)");
        Element acctId = first(first(tx, "CdtrAcct"), "Id");
        if (acctId == null) throw invalid("Transfer " + e2e + " has no creditor account (CdtrAcct/Id)");
        String iban = text(acctId, "IBAN");
        Element othr = first(acctId, "Othr");
        String account = iban != null ? iban : text(othr, "Id");
        if (account == null || account.isBlank()) throw invalid("Transfer " + e2e + " has no creditor account number");
        String scheme = text(first(othr, "SchmeNm"), "Prtry");

        Element agent = first(first(tx, "CdtrAgt"), "FinInstnId");
        String member = text(first(agent, "ClrSysMmbId"), "MmbId");
        String bic = text(agent, "BICFI");
        boolean wallet = scheme != null && Set.WALLET.contains(scheme.trim().toUpperCase(Locale.ROOT));
        String network = member != null && !member.isBlank() ? member.trim() : bic;
        if (network == null || network.isBlank()) {
            throw invalid("Transfer " + e2e + " needs the receiving " + (wallet ? "network" : "bank")
                    + " in CdtrAgt/FinInstnId/ClrSysMmbId/MmbId");
        }
        if (wallet) network = network.toLowerCase(Locale.ROOT);
        String remittance = text(first(tx, "RmtInf"), "Ustrd");
        return new Instruction(e2e.trim(), pesewas, wallet ? "momo" : "bank", network, account.trim(),
                name.trim(), remittance);
    }

    private static final class Set {
        static final java.util.Set<String> WALLET = java.util.Set.of("MSISDN", "MOMO", "MOBILE_MONEY");
    }

    private static Document parse(byte[] bytes) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            DocumentBuilder b = f.newDocumentBuilder();
            b.setErrorHandler(null);
            return b.parse(new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            throw invalid("The pain.001 file is not well-formed XML");
        }
    }

    private static Element first(Element parent, String local) {
        if (parent == null) return null;
        NodeList nodes = parent.getElementsByTagNameNS("*", local);
        return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
    }

    private static List<Element> all(Element parent, String local) {
        NodeList nodes = parent.getElementsByTagNameNS("*", local);
        List<Element> out = new ArrayList<>(nodes.getLength());
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i).getNodeType() == Node.ELEMENT_NODE) out.add((Element) nodes.item(i));
        }
        return out;
    }

    private static String text(Element parent, String local) {
        Element e = first(parent, local);
        if (e == null) return null;
        String t = e.getTextContent();
        return t == null ? null : t.trim();
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("invalid_pain001", message);
    }
}

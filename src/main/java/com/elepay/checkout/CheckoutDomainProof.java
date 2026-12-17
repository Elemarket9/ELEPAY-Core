package com.elepay.checkout;

import java.util.Hashtable;
import javax.naming.NamingException;
import javax.naming.directory.InitialDirContext;
import org.springframework.stereotype.Component;

/** DNS TXT only. Never fetches merchant URLs or accepts a resolver from a merchant. */
@Component
class CheckoutDomainProof {
    boolean matches(String recordName, String expected) {
        var env = new Hashtable<String, String>();
        env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
        env.put("com.sun.jndi.dns.timeout.initial", "1000");
        env.put("com.sun.jndi.dns.timeout.retries", "1");
        try {
            var ctx = new InitialDirContext(env);
            try {
                var records = ctx.getAttributes(recordName + ".", new String[]{"TXT"}).get("TXT");
                if (records == null) return false;
                var values = records.getAll();
                try {
                    while (values.hasMore()) {
                        Object value = values.next();
                        if (expected.equals(value) || ("\"" + expected + "\"").equals(value)) return true;
                    }
                } finally {
                    values.close();
                }
            } finally {
                ctx.close();
            }
        } catch (NamingException unavailable) {
            // An absent record or unavailable resolver cannot authorize redirects.
        }
        return false;
    }
}

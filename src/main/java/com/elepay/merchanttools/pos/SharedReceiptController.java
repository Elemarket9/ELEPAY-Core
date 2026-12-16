package com.elepay.merchanttools.pos;

import static com.elepay.merchanttools.MerchantToolAccess.Resource.ORDER;

import com.elepay.merchanttools.MerchantToolAccess;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** A receipt the customer opens on their own phone, through a link only they were given. */
@RestController
public class SharedReceiptController {
    private final MerchantToolAccess access;
    private final SharedReceiptService receipts;

    public SharedReceiptController(MerchantToolAccess access, SharedReceiptService receipts) {
        this.access = access;
        this.receipts = receipts;
    }

    @PostMapping("/v1/pos/orders/{orderId}/receipt/share")
    public SharedReceiptService.ReceiptLink shareReceipt(@PathVariable UUID orderId) {
        var caller = access.operateAccess(ORDER, orderId);
        access.requireOrderBranch(caller, orderId);
        return receipts.share(orderId);
    }

    @GetMapping("/v1/public/receipts/{token}")
    public ResponseEntity<SharedReceiptService.SharedReceipt> sharedReceipt(@PathVariable String token) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipts.open(token));
    }
}

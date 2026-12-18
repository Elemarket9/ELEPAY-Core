package com.elepay.checkout;

import static com.elepay.merchant.MerchantAccess.Permission.MANAGE;

import com.elepay.merchant.MerchantAccess;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/** Only signed-in merchant administrators may configure or verify their order return. */
@RestController
@RequestMapping("/v1/merchants/{merchantId}/checkout-return")
class CheckoutReturnSettings {
    private final MerchantAccess access;
    private final StoreCheckoutReturns returns;

    CheckoutReturnSettings(MerchantAccess access, StoreCheckoutReturns returns) {
        this.access = access;
        this.returns = returns;
    }

    record ReturnSettingsRequest(@NotBlank @Size(max = 253) String host,
                                 @NotBlank @Size(max = 400) String pathTemplate) {}

    @GetMapping
    public StoreCheckoutReturns.Configuration getCheckoutReturnSettings(@PathVariable UUID merchantId) {
        access.require(merchantId, MANAGE);
        return returns.settings(merchantId);
    }

    @PutMapping
    public StoreCheckoutReturns.Configuration configureCheckoutReturn(@PathVariable UUID merchantId,
            @Valid @RequestBody ReturnSettingsRequest input) {
        var actor = access.require(merchantId, MANAGE).actor();
        return returns.configure(merchantId, input.host(), input.pathTemplate(), actor.subject());
    }

    @PostMapping("/verify")
    public StoreCheckoutReturns.Configuration verifyCheckoutReturnDomain(@PathVariable UUID merchantId) {
        var actor = access.require(merchantId, MANAGE).actor();
        return returns.verify(merchantId, actor.subject());
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void disableCheckoutReturn(@PathVariable UUID merchantId) {
        var actor = access.require(merchantId, MANAGE).actor();
        returns.remove(merchantId, actor.subject());
    }
}

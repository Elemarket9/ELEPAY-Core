package com.elepay.merchanttools.restaurant;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What a guest's phone may do with the code on their table. No sign-in. */
@RestController
@RequestMapping("/v1/public/tables/{token}")
public class PublicTableController {
    private final GuestTableService guests;

    public PublicTableController(GuestTableService guests) { this.guests = guests; }

    public record GuestOrder(List<GuestTableService.Choice> items) {}

    @GetMapping
    public GuestTableService.Menu guestMenu(@PathVariable String token) { return guests.menu(token); }

    @PostMapping("/requests")
    public GuestTableService.RequestStatus guestAsk(@PathVariable String token,
            @RequestHeader("Idempotency-Key") String key, @RequestBody GuestOrder order) {
        return guests.ask(token, key, order.items());
    }

    @GetMapping("/requests/{request}")
    public GuestTableService.RequestStatus guestRequestStatus(@PathVariable String token, @PathVariable UUID request) {
        return guests.status(token, request);
    }
}

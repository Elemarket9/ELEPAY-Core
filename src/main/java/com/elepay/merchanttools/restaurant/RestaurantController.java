package com.elepay.merchanttools.restaurant;

import com.elepay.merchanttools.MerchantToolAccess;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.elepay.merchanttools.MerchantToolAccess.Resource.*;

@RestController
@RequestMapping("/v1/restaurant")
public class RestaurantController {
    private final RestaurantTableService tableService;
    private final ModifierService modifierService;
    private final KdsService kdsService;
    private final KitchenCancellation cancellation;
    private final KitchenStationService stationService;
    private final KdsPrintService printService;
    private final KitchenDeviceService deviceService;
    private final RecipeCostingService recipeService;
    private final RestaurantSplitBillService splitBillService;
    private final MerchantToolAccess access;

    public RestaurantController(
            RestaurantTableService tableService,
            ModifierService modifierService,
            KdsService kdsService,
            KitchenCancellation cancellation,
            RecipeCostingService recipeService,
            RestaurantSplitBillService splitBillService,
            KitchenStationService stationService,
            KdsPrintService printService,
            KitchenDeviceService deviceService,
            MerchantToolAccess access
    ) {
        this.deviceService = deviceService;
        this.stationService = stationService;
        this.printService = printService;
        this.access = access;
        this.tableService = tableService;
        this.modifierService = modifierService;
        this.kdsService = kdsService;
        this.cancellation = cancellation;
        this.recipeService = recipeService;
        this.splitBillService = splitBillService;
    }

    // Floor plan and table endpoints
    public record CreateFloorPlanRequest(UUID merchantId, String name, String layoutJson) {}

    @PostMapping("/floor-plans")
    public RestaurantTableService.FloorPlan createFloorPlan(@RequestBody CreateFloorPlanRequest req) {
        access.manage(req.merchantId());
        return tableService.createFloorPlan(req.merchantId(), req.name(), req.layoutJson());
    }

    @GetMapping("/floor-plans/merchant/{merchantId}")
    public List<RestaurantTableService.FloorPlan> listFloorPlans(@PathVariable UUID merchantId) {
        access.view(merchantId);
        return tableService.listFloorPlans(merchantId);
    }

    public record CreateTableRequest(UUID merchantId, UUID sectionId, String tableNumber, int capacity, UUID branchId) {
        public CreateTableRequest(UUID merchantId, UUID sectionId, String tableNumber, int capacity) {
            this(merchantId, sectionId, tableNumber, capacity, null);
        }
    }

    @PostMapping("/tables")
    public RestaurantTableService.RestaurantTable createTable(@RequestBody CreateTableRequest req) {
        access.manage(req.merchantId());
        access.belongs(req.merchantId(), FLOOR_PLAN, req.sectionId());
        if (req.branchId() != null) access.branch(req.merchantId(), req.branchId());
        return tableService.createTable(req.merchantId(), req.sectionId(), req.tableNumber(), req.capacity(), req.branchId());
    }

    @GetMapping("/tables/merchant/{merchantId}")
    public List<RestaurantTableService.RestaurantTable> listTables(@PathVariable UUID merchantId) {
        var caller = access.viewAccess(merchantId);
        return tableService.listTables(merchantId, caller.branchId());
    }

    @PostMapping("/tables/{tableId}/status")
    public RestaurantTableService.RestaurantTable updateTableStatus(@PathVariable UUID tableId, @RequestParam TableStatus status) {
        var caller = access.operateAccess(TABLE, tableId);
        if (caller != null && caller.branchScoped()) {
            access.requireBranch(caller, tableService.tableBranchId(tableId));
        }
        return tableService.updateTableStatus(tableId, status);
    }

    @PostMapping("/tables/{tableId}/seat")
    public RestaurantTableService.RestaurantTable seatTable(@PathVariable UUID tableId, @RequestParam UUID orderId) {
        UUID merchantId = access.owner(TABLE, tableId);
        var caller = access.operateAccess(merchantId);
        access.belongs(merchantId, ORDER, orderId);
        if (caller != null && caller.branchScoped()) {
            access.requireBranch(caller, tableService.tableBranchId(tableId));
            access.requireOrderBranch(caller, orderId);
        }
        return tableService.seatTable(tableId, orderId);
    }

    @PostMapping("/tables/{tableId}/vacate")
    public RestaurantTableService.RestaurantTable vacateTable(@PathVariable UUID tableId, @RequestParam(defaultValue = "true") boolean markDirty) {
        var caller = access.operateAccess(TABLE, tableId);
        if (caller != null && caller.branchScoped()) {
            access.requireBranch(caller, tableService.tableBranchId(tableId));
        }
        return tableService.vacateTable(tableId, markDirty);
    }

    // Modifier endpoints
    public record CreateModifierGroupRequest(UUID merchantId, String name, int minSelection, int maxSelection, boolean isRequired) {}

    @PostMapping("/modifiers/groups")
    public ModifierService.ModifierGroup createModifierGroup(@RequestBody CreateModifierGroupRequest req) {
        access.manage(req.merchantId());
        return modifierService.createModifierGroup(req.merchantId(), req.name(), req.minSelection(), req.maxSelection(), req.isRequired());
    }

    public record AddModifierOptionRequest(String name, long additionalPricePesewas) {}

    @PostMapping("/modifiers/groups/{groupId}/options")
    public ModifierService.ModifierOption addModifierOption(@PathVariable UUID groupId, @RequestBody AddModifierOptionRequest req) {
        access.manage(MODIFIER_GROUP, groupId);
        return modifierService.addModifierOption(groupId, req.name(), req.additionalPricePesewas());
    }

    @GetMapping("/modifiers/groups/merchant/{merchantId}")
    public List<ModifierService.ModifierGroup> listModifierGroups(@PathVariable UUID merchantId) {
        access.view(merchantId);
        return modifierService.listModifierGroups(merchantId);
    }

    // KDS Settings (urgency thresholds)
    @GetMapping("/kds/settings/{merchantId}")
    public KdsService.UrgencyThresholds getKdsSettings(@PathVariable UUID merchantId) {
        access.view(merchantId);
        return kdsService.getUrgencyThresholds(merchantId);
    }

    public record UpdateKdsSettingsRequest(int warningMinutes, int criticalMinutes) {}

    @PutMapping("/kds/settings/{merchantId}")
    public KdsService.UrgencyThresholds updateKdsSettings(@PathVariable UUID merchantId,
                                                          @RequestBody UpdateKdsSettingsRequest req) {
        access.manage(merchantId);
        return kdsService.updateUrgencyThresholds(merchantId, req.warningMinutes(), req.criticalMinutes());
    }

    // KDS Live Tickets & Bump Bar
    public record CreateTicketRequest(
            UUID merchantId, UUID orderId, UUID tableId, DiningMode diningMode,
            String serverName, String course, List<KdsService.KdsItemInput> items, String notes,
            String clientRef, Integer round
    ) {
        public CreateTicketRequest(
                UUID merchantId, UUID orderId, UUID tableId, DiningMode diningMode,
                String serverName, String course, List<KdsService.KdsItemInput> items, String notes,
                String clientRef
        ) {
            this(merchantId, orderId, tableId, diningMode, serverName, course, items, notes, clientRef, null);
        }
    }

    @PostMapping("/kds/tickets")
    public KdsService.KdsTicket createTicket(@RequestBody CreateTicketRequest req) {
        var caller = access.operateAccess(req.merchantId());
        access.belongs(req.merchantId(), ORDER, req.orderId());
        access.requireOrderBranch(caller, req.orderId());
        if (req.tableId() != null) access.belongs(req.merchantId(), TABLE, req.tableId());
        if (req.items() == null || req.items().isEmpty())
            throw com.elepay.common.ApiException.badRequest("items_required", "A kitchen ticket needs at least one item");
        for (KdsService.KdsItemInput item : req.items()) {
            if (item == null) {
                throw com.elepay.common.ApiException.badRequest("invalid_item", "Kitchen item cannot be null");
            }
            access.belongs(req.merchantId(), ORDER_ITEM, item.orderItemId());
        }
        int round = req.round() == null ? 1 : req.round();
        return kdsService.createTicket(
                req.merchantId(), req.orderId(), req.tableId(), req.diningMode(),
                req.serverName(), req.course(), req.items(), req.notes(), req.clientRef(), round
        );
    }

    @GetMapping("/kds/tickets/active/{merchantId}")
    public List<KdsService.KdsTicket> getActiveTickets(@PathVariable UUID merchantId) {
        var caller = access.viewAccess(merchantId);
        return kdsService.getActiveTickets(merchantId, caller.branchId());
    }

    @PostMapping("/kds/tickets/{ticketId}/bump")
    public KdsService.KdsTicket bumpTicket(@PathVariable UUID ticketId) {
        var caller = access.operateAccess(KDS_TICKET, ticketId);
        access.requireTicketBranch(caller, ticketId);
        return kdsService.bumpTicket(ticketId);
    }

    // Reliable kitchen screen API: change feed, expected-status bumps with action ids, stations, printing

    @GetMapping("/kds/sync")
    public KdsService.SyncResult sync(@RequestParam UUID merchantId, @RequestParam(defaultValue = "0") long since,
                                      @RequestParam(required = false) UUID stationId) {
        var caller = access.viewAccess(merchantId);
        if (stationId != null) access.belongs(merchantId, STATION, stationId);
        return kdsService.sync(merchantId, since, stationId, caller.branchId());
    }

    public record AdvanceRequest(String from, String actionId) {}

    @PostMapping("/kds/tickets/{ticketId}/advance")
    public KdsService.BumpResult advanceTicket(@PathVariable UUID ticketId, @RequestBody AdvanceRequest req) {
        var caller = access.operateAccess(KDS_TICKET, ticketId);
        access.requireTicketBranch(caller, ticketId);
        return kdsService.advanceTicket(ticketId, req.from(), req.actionId());
    }

    @PostMapping("/kds/tickets/{ticketId}/stations/{stationId}/advance")
    public KdsService.BumpResult advanceStation(@PathVariable UUID ticketId, @PathVariable UUID stationId,
                                                @RequestBody AdvanceRequest req) {
        var caller = access.operateAccess(KDS_TICKET, ticketId);
        access.requireTicketBranch(caller, ticketId);
        access.belongs(caller.merchantId(), STATION, stationId);
        return kdsService.advanceStation(ticketId, stationId, req.from(), req.actionId());
    }

    public record CancelRequest(String actionId, String reason) {}

    @PostMapping("/kds/tickets/{ticketId}/cancel")
    public KdsService.BumpResult cancelTicket(@PathVariable UUID ticketId, @RequestBody CancelRequest req) {
        var caller = access.operateAccess(KDS_TICKET, ticketId);
        access.requireTicketBranch(caller, ticketId);
        return cancellation.cancel(ticketId, req.actionId(), req.reason());
    }

    @PostMapping("/kds/tickets/{ticketId}/reprint")
    public KdsPrintService.PrintJob reprint(@PathVariable UUID ticketId, @RequestParam UUID stationId) {
        var caller = access.operateAccess(KDS_TICKET, ticketId);
        access.requireTicketBranch(caller, ticketId);
        access.belongs(caller.merchantId(), STATION, stationId);
        return printService.reprint(ticketId, stationId);
    }

    public record CreateStationRequest(UUID merchantId, String name, UUID branchId, Boolean isDefault,
                                       KitchenStationService.Output output, String printerAddress, Integer paperWidth) {}

    @PostMapping("/kds/stations")
    public KitchenStationService.Station createStation(@RequestBody CreateStationRequest req) {
        access.manage(req.merchantId());
        access.branch(req.merchantId(), req.branchId());
        return stationService.create(req.merchantId(), new KitchenStationService.StationInput(
                req.name(), req.branchId(), Boolean.TRUE.equals(req.isDefault()), req.output(), req.printerAddress(), req.paperWidth()));
    }

    @GetMapping("/kds/stations/merchant/{merchantId}")
    public List<KitchenStationService.Station> listStations(@PathVariable UUID merchantId,
                                                            @RequestParam(required = false) UUID branchId) {
        var caller = access.viewAccess(merchantId);
        UUID effectiveBranch = caller != null && caller.branchScoped() ? caller.branchId() : branchId;
        if (effectiveBranch != null) access.branch(merchantId, effectiveBranch);
        return stationService.list(merchantId, effectiveBranch);
    }

    @PostMapping("/kds/stations/{stationId}/deactivate")
    public ResponseEntity<Void> deactivateStation(@PathVariable UUID stationId) {
        access.manage(STATION, stationId);
        stationService.deactivate(stationId);
        return ResponseEntity.ok().build();
    }

    public record RouteRequest(UUID categoryId, UUID variantId, Boolean autoReady) {
        public RouteRequest(UUID categoryId, UUID variantId) {
            this(categoryId, variantId, false);
        }
    }

    @PostMapping("/kds/stations/{stationId}/routes")
    public ResponseEntity<Void> routeToStation(@PathVariable UUID stationId, @RequestBody RouteRequest req) {
        UUID merchantId = access.manage(STATION, stationId);
        if (req.categoryId() != null) access.belongs(merchantId, CATEGORY, req.categoryId());
        if (req.variantId() != null) access.belongs(merchantId, VARIANT, req.variantId());
        stationService.route(merchantId, stationId, req.categoryId(), req.variantId(), Boolean.TRUE.equals(req.autoReady()));
        return ResponseEntity.ok().build();
    }

    @PostMapping("/kds/orders/{orderId}/receipt/print")
    public KdsPrintService.PrintJob printOrderReceipt(@PathVariable UUID orderId,
                                                      @RequestParam(defaultValue = "false") boolean reprint,
                                                      @RequestParam(required = false) Integer paperWidth) {
        var caller = access.operateAccess(ORDER, orderId);
        access.requireOrderBranch(caller, orderId);
        return printService.enqueueReceipt(caller.merchantId(), orderId, reprint, paperWidth);
    }

    @PostMapping("/kds/print-jobs/claim")
    public ResponseEntity<KdsPrintService.PrintJob> claimPrintJob(@RequestParam UUID merchantId,
                                                                  @RequestParam(required = false) String deviceId,
                                                                  @RequestParam(required = false) String kind) {
        var caller = access.operateAccess(merchantId);
        String effectiveDeviceId = resolvePrintDeviceId(deviceId);
        UUID branchId = caller != null && caller.branchScoped() ? caller.branchId() : null;
        String effectiveKind = resolvePrintKind(kind);
        return printService.claimNext(merchantId, effectiveDeviceId, branchId, effectiveKind).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    public record PrintResultRequest(String deviceId, Boolean printed, String error) {}

    @PostMapping("/kds/print-jobs/{jobId}/result")
    public KdsPrintService.PrintJob reportPrintResult(@PathVariable UUID jobId, @RequestBody PrintResultRequest req) {
        var caller = access.operateAccess(PRINT_JOB, jobId);
        UUID branchId = caller != null && caller.branchScoped() ? caller.branchId() : null;
        if (branchId != null) {
            UUID jobBranchId = printService.printJobBranchId(jobId);
            if (!branchId.equals(jobBranchId)) {
                throw com.elepay.common.ApiException.forbidden("Print job does not belong to your branch");
            }
        }
        String effectiveDeviceId = resolvePrintDeviceId(req.deviceId());
        return printService.report(jobId, effectiveDeviceId, Boolean.TRUE.equals(req.printed()), req.error(), branchId);
    }

    private static String resolvePrintDeviceId(String requestedDeviceId) {
        var actor = com.elepay.identity.Actor.current();
        if ("kitchen".equalsIgnoreCase(actor.keyType()) || actor.isPosTerminalKey()) {
            return actor.subject();
        }
        return requestedDeviceId;
    }

    private static String resolvePrintKind(String requestedKind) {
        if (requestedKind != null && !requestedKind.isBlank()) {
            return requestedKind;
        }
        var actor = com.elepay.identity.Actor.current();
        if (actor.isPosTerminalKey()) {
            return "RECEIPT";
        }
        if ("kitchen".equalsIgnoreCase(actor.keyType())) {
            return "KITCHEN";
        }
        return null;
    }

    // Kitchen devices: pair once with a code, list, revoke

    public record PairingCodeRequest(UUID merchantId, UUID stationId) {}

    @PostMapping("/kds/devices/pairing-codes")
    public KitchenDeviceService.PairingCode createPairingCode(@RequestBody PairingCodeRequest req) {
        access.manage(req.merchantId());
        if (req.stationId() != null) access.belongs(req.merchantId(), STATION, req.stationId());
        return deviceService.createCode(req.merchantId(), req.stationId(), com.elepay.identity.Actor.current().subject());
    }

    @GetMapping("/kds/devices/merchant/{merchantId}")
    public List<com.elepay.identity.ApiKeys.KitchenDevice> listDevices(@PathVariable UUID merchantId) {
        access.manage(merchantId);
        return deviceService.list(merchantId);
    }

    @PostMapping("/kds/devices/{deviceId}/revoke")
    public ResponseEntity<Void> revokeDevice(@PathVariable UUID deviceId, @RequestParam UUID merchantId) {
        access.manage(merchantId);
        deviceService.revoke(merchantId, deviceId);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/kds/items/{itemId}/bump")
    public ResponseEntity<Void> bumpItem(@PathVariable UUID itemId) {
        var caller = access.operateAccess(KDS_ITEM, itemId);
        access.requireKdsItemBranch(caller, itemId);
        kdsService.bumpItem(itemId);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/kds/orders/{orderId}/fire-course")
    public ResponseEntity<Void> fireCourse(@PathVariable UUID orderId, @RequestParam Course course) {
        var caller = access.operateAccess(ORDER, orderId);
        access.requireOrderBranch(caller, orderId);
        kdsService.fireCourse(orderId, course);
        return ResponseEntity.ok().build();
    }

    // Recipe Costing & Stock Linkage
    public record CreateRecipeRequest(
            UUID merchantId, UUID menuItemVariantId, String recipeName,
            BigDecimal yieldQuantity, String preparationInstructions,
            List<RecipeCostingService.IngredientInput> ingredients
    ) {}

    @PostMapping("/recipes")
    public RecipeCostingService.Recipe createRecipe(@RequestBody CreateRecipeRequest req) {
        access.manage(req.merchantId());
        access.belongs(req.merchantId(), VARIANT, req.menuItemVariantId());
        if (req.ingredients() != null)
            for (RecipeCostingService.IngredientInput ing : req.ingredients())
                access.belongs(req.merchantId(), VARIANT, ing.ingredientVariantId());
        return recipeService.createRecipe(
                req.merchantId(), req.menuItemVariantId(), req.recipeName(),
                req.yieldQuantity(), req.preparationInstructions(), req.ingredients()
        );
    }

    @GetMapping("/recipes/{recipeId}/cost")
    public RecipeCostingService.RecipeCostSummary calculateRecipeCost(@PathVariable UUID recipeId) {
        access.view(RECIPE, recipeId);
        return recipeService.calculateRecipeCost(recipeId);
    }

    public record DeductRecipeStockRequest(UUID menuItemVariantId, BigDecimal dishQuantity, UUID warehouseId, UUID referenceId) {}

    @PostMapping("/recipes/deduct-stock")
    public ResponseEntity<Void> deductRecipeStock(@RequestBody DeductRecipeStockRequest req) {
        UUID merchantId = access.manage(VARIANT, req.menuItemVariantId());
        access.belongs(merchantId, WAREHOUSE, req.warehouseId());
        recipeService.deductRecipeStock(req.menuItemVariantId(), req.dishQuantity(), req.warehouseId(), req.referenceId());
        return ResponseEntity.ok().build();
    }

    // Restaurant Split Bill
    @PostMapping("/orders/{orderId}/split-by-seat")
    public RestaurantSplitBillService.RestaurantSplitResult splitBySeat(@PathVariable UUID orderId) {
        var caller = access.viewAccess(ORDER, orderId);
        access.requireOrderBranch(caller, orderId);
        return splitBillService.splitBySeat(orderId);
    }
}

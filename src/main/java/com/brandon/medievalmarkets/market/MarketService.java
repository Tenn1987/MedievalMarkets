package com.brandon.medievalmarkets.market;

import com.brandon.medievalmarkets.hooks.BabBurgHook;
import com.brandon.mpcbridge.api.MpcEconomy;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.format.NamedTextColor.RED;

public final class MarketService {

    private final Plugin plugin;
    private final MpcEconomy mpc; // can be null in standalone mode
    private final BabBurgHook bab;

    private final Map<String, Commodity> commodities = new HashMap<>();
    private final MarketLedger ledger = new MarketLedger();
    private final File ledgerFile;

    private PriceEngine prices;
    private final LogicalTradeService logicalTrades;

    private String wildernessDefaultCurrency = "SHEKEL";

    private static final double DEFAULT_TREASURY_TARGET = 10_000.0;

    /*
     * 0.2.7 catalog expansion:
     * Existing configured commodities keep their prices.
     * Missing legitimate Survival items are added with neutral placeholders
     * for later balancing.
     */
    private static final double AUTO_BASE_VALUE = 10.0;
    private static final double AUTO_ELASTICITY = 0.25;

    /*
     * Items that have an item form but are not legitimately obtainable as
     * inventory items in ordinary Survival play.
     *
     * Pattern-based exclusions (spawn eggs, command blocks, etc.) are handled
     * separately in isSurvivalCommodity().
     */
    private static final Set<Material> SURVIVAL_ITEM_DENYLIST = EnumSet.of(
            Material.BARRIER,
            Material.BEDROCK,
            Material.BUDDING_AMETHYST,
            Material.DEBUG_STICK,
            Material.END_PORTAL_FRAME,
            Material.JIGSAW,
            Material.KNOWLEDGE_BOOK,
            Material.LIGHT,
            Material.PETRIFIED_OAK_SLAB,
            Material.REINFORCED_DEEPSLATE,
            Material.SPAWNER,
            Material.STRUCTURE_BLOCK,
            Material.STRUCTURE_VOID
    );

    public MarketService(Plugin plugin, MpcEconomy mpc) {
        this.plugin = plugin;
        this.mpc = mpc;
        this.bab = new BabBurgHook(plugin);
        this.ledgerFile = new File(plugin.getDataFolder(), "ledger.yml");
        this.logicalTrades = new LogicalTradeService(plugin, mpc, ledger, ledgerFile);
    }

    // ✅ MUST be public because your main plugin is in a different package
    public void init() {
        ensureCompleteSurvivalCatalog();
        loadDefaults();
        loadLedger();
        this.prices = new PriceEngine(ledger, commodities);
    }

    /**
     * Ensures config.yml contains every actual inventory item exposed by the
     * running Paper server that is intended to be obtainable through ordinary
     * Survival gameplay: mining, harvesting, gathering, mob drops, loot,
     * fishing, villager/barter-style acquisition, smelting/cooking, or crafting.
     *
     * Existing hand-tuned entries are never overwritten.
     *
     * The configured currency backing item is deliberately excluded from
     * commodity trading so money does not also become a normal market good.
     */
    private void ensureCompleteSurvivalCatalog() {
        FileConfiguration cfg = plugin.getConfig();

        ConfigurationSection sec = cfg.getConfigurationSection("commodities");
        if (sec == null) {
            sec = cfg.createSection("commodities");
        }

        Set<Material> alreadyConfigured = new HashSet<>();

        for (String key : sec.getKeys(false)) {
            ConfigurationSection csec = sec.getConfigurationSection(key);
            if (csec == null) continue;

            Material configuredMaterial = Material.matchMaterial(
                    csec.getString("material", "")
            );

            if (configuredMaterial != null) {
                alreadyConfigured.add(configuredMaterial);
            }
        }

        Material backingItem = Material.matchMaterial(
                cfg.getString("economy.backing-item", "IRON_NUGGET")
        );

        int added = 0;
        int excluded = 0;

        for (Material material : Material.values()) {
            if (!isSurvivalCommodity(material, backingItem)) {
                excluded++;
                continue;
            }

            if (alreadyConfigured.contains(material)) continue;

            String id = material.name().toLowerCase(Locale.ROOT);
            String path = "commodities." + id;

            cfg.set(path + ".material", material.name());
            cfg.set(path + ".base-value", AUTO_BASE_VALUE);
            cfg.set(path + ".elasticity", AUTO_ELASTICITY);

            alreadyConfigured.add(material);
            added++;
        }

        if (added > 0) {
            plugin.saveConfig();
            plugin.getLogger().info(
                    "[MedievalMarkets] Added " + added
                            + " missing Survival-obtainable items to config.yml."
            );
        }

        plugin.getLogger().info(
                "[MedievalMarkets] Survival commodity catalog contains "
                        + alreadyConfigured.size()
                        + " configured item Materials."
        );

        if (backingItem != null) {
            plugin.getLogger().info(
                    "[MedievalMarkets] Currency backing item "
                            + backingItem.name()
                            + " excluded from ordinary commodity trading."
            );
        }
    }

    /**
     * Filters Paper's Material catalog down to legitimate Survival commodities.
     *
     * Material.isItem() removes technical block states that cannot exist in an
     * inventory. The remaining checks remove operator/creative-only items.
     *
     * This intentionally does NOT require an item to be craftable. Legitimate
     * loot, mob drops, mined materials, fishing loot, rare treasure, etc. are
     * valid market commodities.
     */
    private boolean isSurvivalCommodity(Material material, Material backingItem) {
        if (material == null || material.isAir() || !material.isItem()) return false;

        String name = material.name();

        // Defensive guard for legacy aliases should they ever be exposed.
        if (name.startsWith("LEGACY_")) return false;

        // Spawn eggs are creative/admin items, not commodities.
        if (name.endsWith("_SPAWN_EGG")) return false;

        // Command-block family, including the minecart variant.
        if (name.contains("COMMAND_BLOCK")) return false;

        // Money/backing stays out of the normal commodity catalog.
        if (backingItem != null && material == backingItem) return false;

        return !SURVIVAL_ITEM_DENYLIST.contains(material);
    }

    public void loadDefaults() {
        commodities.clear();

        FileConfiguration cfg = plugin.getConfig();
        ConfigurationSection sec = cfg.getConfigurationSection("commodities");
        if (sec == null) {
            plugin.getLogger().warning("[MedievalMarkets] No 'commodities:' section found in config.yml");
            return;
        }

        int loaded = 0;
        int skipped = 0;

        for (String key : sec.getKeys(false)) {
            ConfigurationSection csec = sec.getConfigurationSection(key);
            if (csec == null) {
                skipped++;
                continue;
            }

            // material
            String matRaw = csec.getString("material", "");
            Material mat = Material.matchMaterial(matRaw);
            if (mat == null) {
                plugin.getLogger().warning("[MedievalMarkets] Bad material for commodity '" + key + "': " + matRaw);
                skipped++;
                continue;
            }

            // Reject stale/non-item/air entries already present in config.yml.
            // ensureCompleteSurvivalCatalog() only governs newly-added entries;
            // this protects existing configuration from poisoning the GUI.
            Material backingItem = Material.matchMaterial(
                    cfg.getString("economy.backing-item", "IRON_NUGGET")
            );
            if (!isSurvivalCommodity(mat, backingItem)) {
                plugin.getLogger().warning(
                        "[MedievalMarkets] Skipping non-Survival commodity '" + key + "': " + mat.name()
                );
                skipped++;
                continue;
            }

            // base + elasticity
            double base = csec.getDouble("base-value", csec.getDouble("base", 1.0));
            double elasticity = csec.getDouble("elasticity", 0.25);

            if (!Double.isFinite(base) || base <= 0) {
                plugin.getLogger().warning("[MedievalMarkets] Bad base-value for commodity '" + key + "': " + base);
                skipped++;
                continue;
            }
            if (!Double.isFinite(elasticity) || elasticity < 0) {
                plugin.getLogger().warning("[MedievalMarkets] Bad elasticity for commodity '" + key + "': " + elasticity);
                skipped++;
                continue;
            }

            Commodity c = new Commodity(key.toLowerCase(Locale.ROOT), mat, base, elasticity);

            // ✅ YOU WERE MISSING THIS LINE (this is why loaded stayed 0)
            register(c);
            loaded++;
        }

        plugin.getLogger().info("[MedievalMarkets] Loaded commodities: " + loaded + " (skipped: " + skipped + ")");
    }

    public void loadLedger() {
        ledger.loadFromFile(plugin, ledgerFile);
    }

    public void saveLedger() {
        synchronized (ledger) {
            if (logicalTrades.isLocked()) return; // preserve recovery boundary until reconciled
            ledger.saveToFile(plugin, ledgerFile);
        }
    }

    public void register(Commodity c) {
        commodities.put(c.id(), c);
    }

    /* =========================
       Queries / Accessors
       ========================= */

    public Map<String, Commodity> commodities() {
        return commodities;
    }

    public boolean isInMarketZone(Player p) {
        return p != null && bab.isInBurg(p.getLocation());
    }

    public UUID townId(Player p) {
        if (p == null) return null;
        return bab.treasuryIdAt(p.getLocation());
    }

    public String burgName(Player p) {
        if (p == null) return null;
        return bab.burgNameAt(p.getLocation());
    }

    public String defaultCurrency(Player p) {
        if (p == null) return wildernessDefaultCurrency;
        String c = bab.currencyAt(p.getLocation());
        if (c == null || c.isBlank()) return wildernessDefaultCurrency;
        return c.toUpperCase(Locale.ROOT);
    }

    public void setWildernessDefaultCurrency(String code) {
        if (code != null && !code.isBlank()) this.wildernessDefaultCurrency = code.toUpperCase(Locale.ROOT);
    }

    public double taxRate(Player p) {
        if (p == null) return 0.0;
        return clampTax(bab.salesTaxRateAt(p.getLocation()));
    }

    public int stock(UUID townId, String commodityId) {
        return ledger.stock(townId, commodityId);
    }


    /**
     * Returns the world/global reference value of a commodity.
     *
     * Intended for external reporting systems such as EconomicReporter.
     * This is the aggregate world-market value, not a local town quote.
     */
    public double globalCommodityValue(String commodityId) {
        if (commodityId == null || commodityId.isBlank() || prices == null) {
            return Double.NaN;
        }

        String id = commodityId.toLowerCase(Locale.ROOT);

        if (!commodities.containsKey(id)) {
            return Double.NaN;
        }

        double value = prices.globalCommodityValue(id);

        if (!Double.isFinite(value) || value <= 0.0) {
            return Double.NaN;
        }

        return value;
    }

    /**
     * Returns the raw local commodity value for a specific town.
     *
     * This intentionally excludes spread, taxation, and currency conversion.
     * It exposes the underlying town market value for external reporting.
     */
    public double townCommodityValue(UUID townId, String commodityId) {
        if (townId == null
                || commodityId == null
                || commodityId.isBlank()
                || prices == null) {
            return Double.NaN;
        }

        String id = commodityId.toLowerCase(Locale.ROOT);

        if (!commodities.containsKey(id)) {
            return Double.NaN;
        }

        double value = prices.commodityValue(townId, id);

        if (!Double.isFinite(value) || value <= 0.0) {
            return Double.NaN;
        }

        return value;
    }

    /* =========================
       Quotes / Pricing
       ========================= */

    public record Quote(double raw, double buyUnit, double sellUnit, long buyEach, long sellEach) {}

    public Quote quote(UUID townId, String commodityId, String currencyCode) {
        Commodity c = commodities.get(commodityId);
        if (c == null || townId == null || prices == null) return new Quote(0, 0, 0, 0, 0);

        double factor = currencyFactor(currencyCode);
        if (!Double.isFinite(factor) || factor <= 0) return new Quote(0, 0, 0, 0, 0);
        return quoteWithFactor(townId, commodityId, factor, defendedSpread(townId, currencyCode, factor));
    }

    private Quote quoteWithFactor(UUID townId, String commodityId, double factor, double spread) {
        double raw = prices.commodityValue(townId, commodityId) * factor;
        if (!Double.isFinite(raw) || raw <= 0) return new Quote(0, 0, 0, 0, 0);
        double safeRaw = Math.max(0.0001, raw);
        double buyUnit = safeRaw * (1.0 + spread);
        double sellUnit = safeRaw * (1.0 - spread);

        long buyEach = safeCeilToLong(buyUnit);
        long sellEach = safeFloorToLong(sellUnit);

        return new Quote(raw, buyUnit, sellUnit, buyEach, sellEach);
    }

    /* =========================
       Trades
       ========================= */

    /** Public cross-plugin API. One real bread unit is purchased and immediately consumed. */
    public String buyLogicalMeal(UUID transactionId, UUID citizen, UUID treasury, String currency, double taxRate) {
        if (prices == null || !org.bukkit.Bukkit.isPrimaryThread()) return "UNAVAILABLE";
        Commodity bread = commodities.get("bread");
        if (bread == null || bread.material() != Material.BREAD || treasury == null) return "UNAVAILABLE";
        Quote q = quote(treasury, "bread", currency);
        if (!Double.isFinite(q.buyUnit()) || q.buyUnit() <= 0) return "UNAVAILABLE";
        long subtotal = safeCeilToLong(q.buyUnit());
        long total;
        try { total = Math.addExact(subtotal, salesTax(subtotal, clampTax(taxRate))); }
        catch (ArithmeticException ex) { return "UNAVAILABLE"; }
        return logicalTrades.meal(transactionId, citizen, treasury, currency, total);
    }

    private record StockedMeal(MealChoice choice, int stock) {}
    private record MealOffer(MealChoice choice, String failure, java.util.List<StockedMeal> offers) {
        MealOffer(MealChoice choice, String failure) { this(choice, failure, java.util.List.of()); }
    }

    /** Select the least expensive edible stocked item, including the town's sales tax. */
    private MealOffer selectMeal(UUID treasury, String currency, double taxRate) {
        if (prices == null || treasury == null || !org.bukkit.Bukkit.isPrimaryThread()
                || !logicalTrades.isReady()) return new MealOffer(null, "UNAVAILABLE");
        if (logicalTrades.isLocked()) return new MealOffer(null, "LOCKED");
        double factor = currencyFactor(currency);
        if (!Double.isFinite(factor) || factor <= 0) return new MealOffer(null, "UNAVAILABLE");
        double spread = defendedSpread(treasury, currency, factor);
        MealChoice best = null;
        java.util.List<StockedMeal> offers = new java.util.ArrayList<>();
        boolean hasFood = false;
        for (Commodity c : commodities.values()) {
            // Cake is food even though it is placed before eating. One item = one logical meal.
            if (!c.material().isEdible() && c.material() != Material.CAKE) continue;
            if(c.material()==Material.POISONOUS_POTATO)continue;
            if (ledger.stock(treasury, c.id()) <= 0) continue;
            hasFood = true;
            Quote q = quoteWithFactor(treasury, c.id(), factor, spread);
            if (!Double.isFinite(q.buyUnit()) || q.buyUnit() <= 0) continue;
            long subtotal = safeCeilToLong(q.buyUnit());
            try {
                long total = Math.addExact(subtotal, salesTax(subtotal, clampTax(taxRate)));
                MealChoice candidate = MealChoice.cheaper(null, c.id(), total);
                if (candidate != null) {
                    offers.add(new StockedMeal(candidate, ledger.stock(treasury, c.id())));
                    best = MealChoice.cheaper(best, c.id(), total);
                }
            } catch (ArithmeticException ignored) { /* unrepresentable quote */ }
        }
        offers.sort(java.util.Comparator.comparingLong((StockedMeal o) -> o.choice().total())
                .thenComparing(o -> o.choice().commodityId()));
        return new MealOffer(best, best != null ? null : hasFood ? "UNAVAILABLE" : "OUT_OF_STOCK",
                java.util.List.copyOf(offers));
    }

    /** Read-only sorted food offers using the same pricing rules as actual purchases. */
    public java.util.List<String> listLogicalMealOffers(UUID treasury, String currency, double taxRate) {
        MealOffer offer = selectMeal(treasury, currency, taxRate);
        if (offer.choice() == null) return java.util.List.of(offer.failure());
        return offer.offers().stream().map(o -> o.choice().commodityId() + " | stock " + o.stock()
                + " | " + o.choice().total() + " " + currency).toList();
    }

    /** Read-only market quote for a later bank-funded meal. */
    public String quoteLogicalMeal(UUID treasury, String currency, double taxRate) {
        MealOffer offer = selectMeal(treasury, currency, taxRate);
        if (offer.choice() == null) return offer.failure();
        return "QUOTE:" + offer.choice().total() + ":" + offer.choice().commodityId();
    }

    /** New citizen API; returns exact charged amount and consumed commodity. */
    public String buyLogicalMealV2(UUID transactionId, UUID citizen, UUID treasury, String currency, double taxRate) {
        MealOffer offer = selectMeal(treasury, currency, taxRate);
        if (offer.choice() == null) return offer.failure();
        MealChoice choice = offer.choice();
        String result = logicalTrades.meal(transactionId, citizen, treasury, currency,
                choice.commodityId(), choice.total());
        return result.startsWith("FED:") ? result + ":" + choice.commodityId() : result;
    }

    /** Verified available foreign balances; never converts or transfers money. */
    public String logicalForeignFunds(UUID citizen, String currency) {
        return logicalTrades.foreignFunds(citizen, currency);
    }

    /** Explicit sponsor-to-citizen transfer; no currency is minted. */
    public String fundLogicalCitizen(UUID sponsor, UUID citizen, String currency, long amount) {
        return logicalTrades.fund(sponsor, citizen, currency, amount);
    }

    /** Treasury-funded salary; pending until the civic payroll record is saved. */
    public String payLogicalSalary(UUID txn, UUID treasury, UUID citizen, String currency, long amount) {
        return logicalTrades.salary(txn, treasury, citizen, currency, amount);
    }

    private long[] produceQuote(UUID town,String currency,String commodity,int quantity,double taxRate,boolean purchase){
        if(!logicalTrades.isReady()||logicalTrades.isLocked()||town==null||quantity<=0||quantity>64
                ||currency==null||LogicalTradeService.stockKey(commodity)==null||!commodities.containsKey(commodity)
                ||(purchase&&(!"wheat".equals(commodity)||ledger.stock(town,commodity)<quantity)))return null;
        Material expected=switch(commodity){
            case "wheat" -> Material.WHEAT; case "beetroot" -> Material.BEETROOT;
            case "carrot" -> Material.CARROT; case "potato" -> Material.POTATO;
            case "bread" -> Material.BREAD; case "oak_log" -> Material.OAK_LOG;
            default -> null;
        };
        if(expected==null||commodities.get(commodity).material()!=expected)return null;
        Quote q=quote(town,commodity,currency);
        double unit=purchase?q.buyUnit():q.sellUnit();
        if(!Double.isFinite(unit)||unit<=0)return null;
        long gross=purchase?safeCeilToLong(unit*quantity):safeFloorToLong(unit*quantity);
        if(!purchase&&gross<=0&&ledger.stock(town,commodity)<1)gross=1;
        long tax=salesTax(gross,clampTax(taxRate));
        try{
            long net=purchase?Math.addExact(gross,tax):Math.subtractExact(gross,tax);
            if(gross<=0||net<=0||net>9_007_199_254_740_991L||gross>9_007_199_254_740_991L)return null;
            return new long[]{gross,tax,net};
        }catch(ArithmeticException ex){return null;}
    }

    public String quoteLogicalProduce(UUID town,String currency,String commodity,int quantity,double taxRate,boolean purchase){
        if(logicalTrades.isLocked())return "LOCKED";
        long[] q=produceQuote(town,currency,commodity,quantity,taxRate,purchase);
        return q==null?"NO_PAYABLE_QUOTE":"QUOTE:"+quantity+":"+q[0]+":"+q[1]+":"+q[2];
    }

    public String tradeLogicalProduce(UUID txn,String burgId,UUID town,UUID citizen,String currency,String commodity,
                                  int quantity,double taxRate,long beforeQty,long beforeSeeds,UUID priorSale,boolean purchase){
        if(logicalTrades.isLocked())return "LOCKED";
        long[] q=produceQuote(town,currency,commodity,quantity,taxRate,purchase);
        if(q==null)return "NO_PAYABLE_QUOTE";
        return logicalTrades.tradeProduce(txn,town,citizen,currency,
                new LogicalTradeService.ProduceSale(burgId,quantity,q[0],q[1],beforeQty,beforeSeeds,priorSale,commodity,purchase));
    }

    public String quoteLogicalWheatSale(UUID town,String currency,int quantity,double taxRate){
        return quoteLogicalProduce(town,currency,"wheat",quantity,taxRate,false);
    }
    public String sellLogicalWheat(UUID txn,String burgId,UUID town,UUID citizen,String currency,int quantity,
                                  double taxRate,long beforeWheat,long beforeSeeds,UUID priorSale){
        return tradeLogicalProduce(txn,burgId,town,citizen,currency,"wheat",quantity,taxRate,beforeWheat,beforeSeeds,priorSale,false);
    }
    public boolean acknowledgeLogicalWheatSale(UUID txn){return logicalTrades.acknowledgeSale(txn);}
    public boolean acknowledgeLogicalProduce(UUID txn,boolean purchase){
        return purchase?logicalTrades.acknowledgePurchase(txn):logicalTrades.acknowledgeSale(txn);
    }

    public boolean acknowledgeLogicalSalary(UUID txn) { return logicalTrades.acknowledgeSalary(txn); }

    public String logicalCitizenBalance(UUID citizen, String currency) {
        return logicalTrades.balance(citizen, currency);
    }

    /** Called only after the civic record has been saved successfully. */
    public boolean acknowledgeLogicalMeal(UUID transactionId) {
        return logicalTrades.acknowledge(transactionId);
    }

    public boolean buy(Player buyer, String commodityId, int qty, String currencyCode) {
        if (buyer == null) return false;
        if (logicalTrades.isLocked()) {
            buyer.sendMessage(text("Market paused for logical transaction reconciliation.", RED));
            return false;
        }

        if (mpc == null) {
            buyer.sendMessage(text("Economy unavailable (MPCBridge not found).", RED));
            return false;
        }

        UUID townId = bab.treasuryIdAt(buyer.getLocation());
        if (townId == null) return false;

        Commodity c = commodities.get(commodityId);
        if (c == null || qty <= 0) return false;

        String cur = currencyCode.toUpperCase(Locale.ROOT);

        // Enforce stock before charging player
        int available = ledger.stock(townId, commodityId); // <-- you likely already have this accessor
        if (available <= 0) {
            buyer.sendMessage(text("Out of stock.", RED));
            return false;
        }

        int qtyToAttempt = Math.min(qty, available); qtyToAttempt = Math.min(qty, available);

        Quote q = quote(townId, commodityId, cur);
        if (!(q.buyUnit > 0.0) || Double.isNaN(q.buyUnit) || Double.isInfinite(q.buyUnit)) return false;

        long costCoins = safeCeilToLong(q.buyUnit * (double) qtyToAttempt);
        if (costCoins <= 0) return false;

        double taxRate = clampTax(bab.salesTaxRateAt(buyer.getLocation()));
        long taxCoins = salesTax(costCoins, taxRate);

        long grandCoins;
        try {
            grandCoins = Math.addExact(costCoins, taxCoins);
        } catch (ArithmeticException ex) {
            buyer.sendMessage(text("Trade total overflow.", RED));
            return false;
        }

        UUID playerId = buyer.getUniqueId();

        try {
            if (!mpc.withdraw(playerId, cur, (double) grandCoins)) return false;
            mpc.deposit(townId, cur, (double) grandCoins);

            ItemStack stack = new ItemStack(c.material(), qtyToAttempt);
            Map<Integer, ItemStack> leftovers = buyer.getInventory().addItem(stack);

            int notGiven = leftovers.values().stream().mapToInt(ItemStack::getAmount).sum();
            int given = qtyToAttempt - notGiven;

            if (given > 0) {
                ledger.recordDemand(townId, commodityId, given);
                ledger.removeStock(townId, commodityId, given); // <-- this reduces reserves
            }


            // If nothing fit in inventory, refund the player
            if (given <= 0) {
                mpc.withdraw(townId, cur, (double) grandCoins);
                mpc.deposit(playerId, cur, (double) grandCoins);
                buyer.sendMessage(text("Inventory full.", RED));
                return false;
            }

            return true;

        } catch (RuntimeException ex) {
            plugin.getLogger().warning("[MM][BUY] Exception: " + ex.getMessage());
            return false;
        }
    }

    public boolean sell(Player seller, String commodityId, int qty, String currencyCode) {
        if (seller == null) return false;
        if (logicalTrades.isLocked()) {
            seller.sendMessage(text("Market paused for logical transaction reconciliation.", RED));
            return false;
        }
        if (mpc == null) {
            seller.sendMessage(text("Economy unavailable (MPCBridge not found).", RED));
            return false;
        }

        UUID townId = bab.treasuryIdAt(seller.getLocation());
        if (townId == null) return false;

        Commodity c = commodities.get(commodityId);
        if (c == null || qty <= 0) return false;

        String cur = currencyCode.toUpperCase(Locale.ROOT);

        int removed = removeMaterial(seller, c.material(), qty);
        if (removed <= 0) return false;

        Quote q = quote(townId, commodityId, cur);
        if (!(q.sellUnit > 0.0) || Double.isNaN(q.sellUnit) || Double.isInfinite(q.sellUnit)) {
            seller.getInventory().addItem(new ItemStack(c.material(), removed));
            return false;
        }

        long payoutCoins = safeFloorToLong(q.sellUnit * (double) removed);

        if (payoutCoins <= 0) {
            // ✅ Conditional bootstrap: only allow a 1-coin floor if town has < 1 in stock
            int currentStock = ledger.stock(townId, commodityId);

            if (currentStock < 1) {
                payoutCoins = 1; // town will buy 1 unit to seed inventory
            } else {
                seller.getInventory().addItem(new ItemStack(c.material(), removed));
                seller.sendMessage(text("Not worth 1 coin here in " + cur + ".", RED));
                return false;
            }
        }


        double taxRate = clampTax(bab.salesTaxRateAt(seller.getLocation()));
        long taxCoins = salesTax(payoutCoins, taxRate);

        long netCoins = payoutCoins - taxCoins;
        if (netCoins <= 0) {
            seller.getInventory().addItem(new ItemStack(c.material(), removed));
            seller.sendMessage(text("Sale too small after tax.", RED));
            return false;
        }

        try {
            if (!mpc.withdraw(townId, cur, (double) netCoins)) {
                seller.getInventory().addItem(new ItemStack(c.material(), removed));
                seller.sendMessage(text("Town treasury cannot afford this purchase.", RED));
                return false;
            }

            mpc.deposit(seller.getUniqueId(), cur, (double) netCoins);

            ledger.recordSupply(townId, commodityId, removed);
            ledger.addStock(townId, commodityId, removed);

            return true;

        } catch (RuntimeException ex) {
            seller.getInventory().addItem(new ItemStack(c.material(), removed));
            plugin.getLogger().warning("[MM][SELL] Exception: " + ex.getMessage());
            return false;
        }
    }

    /* =========================
       Liquidity helpers
       ========================= */

    private double treasuryTarget() {
        try {
            return plugin.getConfig().getDouble("market.treasury-target", DEFAULT_TREASURY_TARGET);
        } catch (Exception ignored) {
            return DEFAULT_TREASURY_TARGET;
        }
    }

    private double currencyFactor(String currencyCode) {
        if (currencyCode == null) return Double.NaN;
        String reference = plugin.getConfig().getString("economy.price-reference-currency", "SHEKEL")
                .trim().toUpperCase(Locale.ROOT);
        String target = currencyCode.trim().toUpperCase(Locale.ROOT);
        if (reference.equals(target)) return 1.0;
        try {
            if (mpc == null || !mpc.isReady()) return Double.NaN;
            return CurrencyPricing.factor(reference, target, mpc.allRates());
        } catch (RuntimeException ex) { return Double.NaN; }
    }

    private double treasuryStress01(UUID townId, String currencyCode, double factor) {
        if (mpc == null) return 0.0;

        double target = Math.max(1.0, treasuryTarget());
        double bal = mpcBalanceSafe(townId, currencyCode);
        if (!Double.isFinite(bal)) return 0.0;

        double t = (bal / factor) / target;
        if (t < 0.0) t = 0.0;
        if (t > 1.0) t = 1.0;

        return 1.0 - t;
    }

    private double defendedSpread(UUID townId, String currencyCode, double factor) {
        double base = 0.08;
        double stress = treasuryStress01(townId, currencyCode, factor);
        return base + (0.35 * stress);
    }

    private double mpcBalanceSafe(UUID walletId, String cur) {
        try {
            return mpc.balance(walletId, cur);
        } catch (Throwable ignored) {
            return Double.NaN;
        }
    }

    private double clampTax(double rate) {
        if (!Double.isFinite(rate)) return 0.0;
        if (rate < 0.0) return 0.0;
        if (rate > 0.25) return 0.25;
        return rate;
    }

    private long salesTax(long coins, double rate) {
        if (coins <= 0) return 0;
        if (!(rate > 0.0)) return 0;
        double t = (double) coins * rate;
        long out = safeCeilToLong(t);
        return Math.max(0L, out);
    }

    private long safeCeilToLong(double v) {
        if (!Double.isFinite(v) || v <= 0) return 0L;
        double c = Math.ceil(v);
        if (c > (double) Long.MAX_VALUE) return Long.MAX_VALUE;
        return (long) c;
    }

    private long safeFloorToLong(double v) {
        if (!Double.isFinite(v) || v <= 0) return 0L;
        double f = Math.floor(v);
        if (f > (double) Long.MAX_VALUE) return Long.MAX_VALUE;
        return (long) f;
    }

    private int removeMaterial(Player player, Material mat, int qty) {
        if (player == null || mat == null || qty <= 0) return 0;

        PlayerInventory inv = player.getInventory();
        int removed = 0;

        for (int slot = 0; slot < inv.getSize(); slot++) {
            ItemStack it = inv.getItem(slot);
            if (it == null || it.getType() != mat) continue;

            int take = Math.min(it.getAmount(), qty - removed);
            if (take <= 0) break;

            it.setAmount(it.getAmount() - take);
            if (it.getAmount() <= 0) inv.setItem(slot, null);

            removed += take;
            if (removed >= qty) break;
        }

        return removed;
    }
}
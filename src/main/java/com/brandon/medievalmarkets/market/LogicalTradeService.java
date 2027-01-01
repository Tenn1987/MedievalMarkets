package com.brandon.medievalmarkets.market;

import com.brandon.mpcbridge.api.MpcEconomy;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.UUID;
import java.util.Properties;

/**
 * Experimental main-thread settlement. A durable pending marker prevents automatic
 * retries after ambiguous wallet/ledger/civic writes. Never mint or silently refund.
 * Requires the known MPC wallets.yml layout and matching persisted/live balances.
 */
final class LogicalTradeService {
    private static final long MAX_EXACT = 9_007_199_254_740_991L;
    private final Plugin plugin;
    private final MpcEconomy mpc;
    private final MarketLedger ledger;
    private final File ledgerFile;
    private final Path pending;

    LogicalTradeService(Plugin plugin, MpcEconomy mpc, MarketLedger ledger, File ledgerFile) {
        this.plugin = plugin;
        this.mpc = mpc;
        this.ledger = ledger;
        this.ledgerFile = ledgerFile;
        this.pending = plugin.getDataFolder().toPath().resolve("logical-trade.pending");
    }

    boolean isLocked() {
        if(Files.exists(pending))return true;
        for(String[] entry:new String[][]{{"BurgsAndBanners","farm-harvest.pending"},{"BurgsAndBanners","citizen-work.pending"},
                {"BankersAndBonds","logical-fx.pending"}}){
            Plugin other=Bukkit.getPluginManager().getPlugin(entry[0]);
            if(other!=null&&Files.exists(other.getDataFolder().toPath().resolve(entry[1])))return true;
        }
        return false;
    }

    boolean isReady() {
        return Bukkit.isPrimaryThread() && plugin.getConfig().getBoolean("logical-trades.enabled", false)
                && mpc != null && mpc.isReady();
    }

    private static boolean validCode(String currency) {
        return currency != null && currency.matches("[A-Z0-9_-]{1,32}");
    }

    private long verifiedBalance(UUID account, String currency) throws Exception {
        if (account == null || !validCode(currency) || !mpc.isReady()) throw new IOException("Wallet unavailable");
        Plugin provider = Bukkit.getPluginManager().getPlugin("MultiPolarCurrency");
        if (provider == null || !provider.isEnabled()) throw new IOException("MPC unavailable");
        File file = new File(provider.getDataFolder(), "wallets.yml");
        if (!file.isFile()) throw new IOException("MPC wallet file unavailable");
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file);
        ConfigurationSection players = yaml.getConfigurationSection("players");
        if (players == null) throw new IOException("Unknown MPC wallet format");
        String path = "players." + account + ".currencies." + currency;
        Object stored = yaml.get(path);
        if (stored != null && !(stored instanceof Integer) && !(stored instanceof Long))
            throw new IOException("Non-integer persisted wallet");
        long disk = stored == null ? 0 : ((Number)stored).longValue();
        double live = mpc.balance(account, currency);
        if (disk < 0 || disk > MAX_EXACT || !Double.isFinite(live) || live != (double)disk)
            throw new IOException("Wallet mismatch or unsupported balances");
        return disk;
    }

    String balance(UUID citizen, String currency) {
        if (!isReady()) return "UNAVAILABLE";
        try { return Long.toString(verifiedBalance(citizen, currency)); }
        catch (Exception ex) { return "UNAVAILABLE"; }
    }

    String foreignFunds(UUID citizen, String adopted) {
        if (!isReady() || citizen == null || !validCode(adopted)) return "UNAVAILABLE";
        if (isLocked()) return "LOCKED";
        try {
            var rates = mpc.allRates();
            if (rates == null || !rates.containsKey(adopted)) return "UNAVAILABLE";
            boolean foreign = false;
            for (String code : rates.keySet()) {
                if (!validCode(code)) return "UNAVAILABLE";
                if (!code.equals(adopted) && verifiedBalance(citizen, code) > 0) foreign = true;
            }
            return foreign ? "FOREIGN_FUNDS" : "NO_FOREIGN_FUNDS";
        } catch (Exception ex) { return "UNAVAILABLE"; }
    }

    String meal(UUID txn, UUID citizen, UUID town, String currency, long cost) {
        return meal(txn, citizen, town, currency, "bread", cost);
    }

    String meal(UUID txn, UUID citizen, UUID town, String currency, String commodityId, long cost) {
        if (commodityId == null || commodityId.isBlank()) return "UNAVAILABLE";
        return settle(txn, citizen, town, currency, cost, commodityId, "meal");
    }

    String fund(UUID sponsor, UUID citizen, String currency, long amount) {
        return settle(UUID.randomUUID(), sponsor, citizen, currency, amount, null, "fund");
    }

    String salary(UUID txn, UUID treasury, UUID citizen, String currency, long amount) {
        return settle(txn, treasury, citizen, currency, amount, null, "salary");
    }

    /** The legacy lastSaleId is the most recent goods-trade marker (buy or sell). */
    record ProduceSale(String burgId,int quantity,long gross,long tax,long beforeWheat,long beforeSeeds,UUID lastSale,
                       String commodity,boolean purchase) {
        ProduceSale(String burgId,int quantity,long gross,long tax,long beforeWheat,long beforeSeeds,UUID lastSale){
            this(burgId,quantity,gross,tax,beforeWheat,beforeSeeds,lastSale,"wheat",false);
        }
    }

    static String stockKey(String commodity){
        if(commodity==null)return null;
        return switch(commodity){
            case "wheat" -> "wheat"; case "beetroot" -> "beetroot";
            case "carrot" -> "carrots"; case "potato" -> "potatoes";
            case "bread" -> "bread"; case "oak_log" -> "oakLogs";
            default -> null;
        };
    }
    private static String seedKey(String commodity){
        return "wheat".equals(commodity)?"seeds":"beetroot".equals(commodity)?"beetrootSeeds":null;
    }
    private static String sellerRole(String commodity){
        return "bread".equals(commodity)?"BAKER":"oak_log".equals(commodity)?"WOODSMAN":"FARMER";
    }
    String sellWheat(UUID txn,UUID town,UUID citizen,String currency,ProduceSale sale) {
        if(sale==null||sale.purchase()||!"wheat".equals(sale.commodity()))return "UNAVAILABLE";
        return tradeProduce(txn,town,citizen,currency,sale);
    }

    String tradeProduce(UUID txn,UUID town,UUID citizen,String currency,ProduceSale sale){
        if(sale==null||stockKey(sale.commodity())==null||sale.quantity()<=0||sale.quantity()>64
                ||sale.beforeWheat()<0||sale.beforeSeeds()<0||sale.tax()<0||sale.gross()<=0
                ||txn==null||txn.equals(sale.lastSale()))return "UNAVAILABLE";
        long amount;
        try{
            if(sale.purchase()){
                if(!"wheat".equals(sale.commodity()))return "UNAVAILABLE";
                Math.addExact(sale.beforeWheat(),sale.quantity());
                amount=Math.addExact(sale.gross(),sale.tax());
            }else{
                if(sale.beforeWheat()<sale.quantity()||sale.gross()<=sale.tax())return "UNAVAILABLE";
                amount=sale.gross()-sale.tax();
            }
        }catch(ArithmeticException ex){return "UNAVAILABLE";}
        String op=sale.purchase()?"purchase":"sale";
        String result=settle(txn,sale.purchase()?citizen:town,sale.purchase()?town:citizen,currency,amount,sale.commodity(),op,sale);
        String prefix=sale.purchase()?"BOUGHT:":"SOLD:";
        return result.startsWith(prefix)?prefix+sale.quantity()+":"+sale.gross()+":"+sale.tax()+":"+amount:result;
    }

    private void verifyProduce(UUID town,UUID citizen,String currency,ProduceSale sale,UUID transaction,boolean after) throws Exception {
        Plugin bab=Bukkit.getPluginManager().getPlugin("BurgsAndBanners");
        if(bab==null||!bab.isEnabled()||sale.burgId()==null||!sale.burgId().matches("[A-Za-z0-9_-]{1,80}"))
            throw new IOException("Civic registry unavailable");
        if(Files.exists(bab.getDataFolder().toPath().resolve("farm-harvest.pending"))
                ||Files.exists(bab.getDataFolder().toPath().resolve("citizen-work.pending")))
            throw new IOException("Civic recovery pending");
        Plugin bank=Bukkit.getPluginManager().getPlugin("BankersAndBonds");
        if(bank!=null&&Files.exists(bank.getDataFolder().toPath().resolve("logical-fx.pending")))
            throw new IOException("Bank recovery pending");
        YamlConfiguration yaml=new YamlConfiguration();
        yaml.load(new File(bab.getDataFolder(),"burgs.yml"));
        String base="burgs."+sale.burgId()+".";
        String person=base+"citizens."+citizen+".";
        String stock=base+"farmStocks."+citizen+".";
        UUID marker=after?transaction:sale.lastSale();
        String key=stockKey(sale.commodity()),seed=seedKey(sale.commodity());
        if(key==null)throw new IOException("Unknown trade commodity");
        long expected=after?Math.addExact(sale.beforeWheat(),sale.purchase()?sale.quantity():-sale.quantity()):sale.beforeWheat();
        // Missing stock is valid only for a first purchase with zero starting stock.
        Object raw=yaml.get(stock+key), rawSeed=seed==null?null:yaml.get(stock+seed);
        long disk=raw==null&&sale.purchase()&&!after?0:integer(raw);
        long diskSeed=seed==null?0:rawSeed==null&&sale.purchase()&&!after?0:integer(rawSeed);
        if(!town.toString().equals(yaml.get(base+"treasuryUuid"))||!currency.equals(yaml.get(base+"currency"))
                ||!(sale.purchase()?"BAKER":sellerRole(sale.commodity())).equals(yaml.get(person+"role"))
                ||integer(yaml.get(person+"lifePoints"))<=0||disk!=expected||diskSeed!=sale.beforeSeeds()
                ||!java.util.Objects.equals(marker==null?null:marker.toString(),yaml.get(stock+"lastSaleId")))
            throw new IOException("Persisted produce or civic identity mismatch");
    }

    private static long integer(Object value) throws IOException {
        if(!(value instanceof Integer)&&!(value instanceof Long))throw new IOException("Invalid civic quantity");
        return ((Number)value).longValue();
    }

    private String settle(UUID txn, UUID from, UUID to, String currency, long amount, String commodityId, String operation) {
        return settle(txn,from,to,currency,amount,commodityId,operation,null);
    }

    private String settle(UUID txn, UUID from, UUID to, String currency, long amount, String commodityId, String operation,ProduceSale sale) {
        boolean meal = sale==null && commodityId != null;
        boolean purchase=sale!=null&&sale.purchase();
        if (!isReady() || txn == null || from == null || to == null || from.equals(to)
                || !validCode(currency) || amount <= 0 || amount > MAX_EXACT) return "UNAVAILABLE";
        if (isLocked()) return "LOCKED";
        synchronized (ledger) {
            boolean prepared = false;
            try {
                long beforeFrom = verifiedBalance(from, currency);
                long beforeTo = verifiedBalance(to, currency);
                UUID marketTown=(meal||purchase)?to:from;
                int stock=(meal||sale!=null)?ledger.stock(marketTown,commodityId):0;
                if(sale!=null){
                    verifyProduce(marketTown,purchase?from:to,currency,sale,txn,false);
                    if(purchase&&stock<sale.quantity())return "OUT_OF_STOCK";
                    if(!purchase&&!ledger.canAddStock(marketTown,commodityId,sale.quantity()))return "MARKET_FULL";
                }
                if (meal && stock < 1) return "OUT_OF_STOCK";
                if (beforeFrom < amount) return "INSUFFICIENT_FUNDS";
                if (beforeTo > MAX_EXACT - amount) return "UNAVAILABLE";
                Properties journal = new Properties();
                journal.setProperty("transaction", txn.toString());
                journal.setProperty("operation", operation);
                journal.setProperty("from", from.toString());
                journal.setProperty("to", to.toString());
                journal.setProperty("currency", currency);
                journal.setProperty("amount", Long.toString(amount));
                journal.setProperty("beforeFrom", Long.toString(beforeFrom));
                journal.setProperty("beforeTo", Long.toString(beforeTo));
                if (meal||sale!=null) journal.setProperty("commodity", commodityId);
                if(sale!=null){
                    journal.setProperty("burgId",sale.burgId());
                    journal.setProperty("quantity",Integer.toString(sale.quantity()));
                    journal.setProperty("gross",Long.toString(sale.gross()));
                    journal.setProperty("tax",Long.toString(sale.tax()));
                    journal.setProperty("beforeWheat",Long.toString(sale.beforeWheat()));
                    journal.setProperty("beforeSeeds",Long.toString(sale.beforeSeeds()));
                    journal.setProperty("lastSale",sale.lastSale()==null?"":sale.lastSale().toString());
                    journal.setProperty("beforeSupply",Integer.toString(ledger.supply(marketTown,commodityId)));
                    journal.setProperty("beforeQuantity",Long.toString(sale.beforeWheat()));
                }
                journal.setProperty("beforeStock", Integer.toString(stock));
                journal.setProperty("beforeDemand", Integer.toString(meal||purchase ? ledger.demand(marketTown, commodityId) : 0));
                journal.setProperty("phase", "PENDING");
                Files.createDirectories(pending.getParent());
                writeNew(pending, journal);
                prepared = true;

                if (!mpc.withdraw(from, currency, (double)amount)
                        || verifiedBalance(from, currency) != beforeFrom - amount
                        || verifiedBalance(to, currency) != beforeTo)
                    throw new IOException("Debit not verified");
                mpc.deposit(to, currency, (double)amount);
                if (verifiedBalance(from, currency) != beforeFrom - amount
                        || verifiedBalance(to, currency) != beforeTo + amount)
                    throw new IOException("Credit not verified");

                if (meal) {
                    if (ledger.removeStock(to, commodityId, 1) != 1) throw new IOException("Stock changed");
                    ledger.recordDemand(to, commodityId, 1);
                    ledger.saveChecked(ledgerFile);
                }
                if(purchase){
                    if(ledger.removeStock(marketTown,commodityId,sale.quantity())!=sale.quantity())throw new IOException("Input stock changed");
                    ledger.recordDemand(marketTown,commodityId,sale.quantity());
                    ledger.saveChecked(ledgerFile);
                }else if(sale!=null){
                    ledger.addStock(from,commodityId,sale.quantity());
                    if(ledger.stock(from,commodityId)!=stock+sale.quantity())throw new IOException("Market stock mismatch");
                    ledger.recordSupply(from,commodityId,sale.quantity());
                    ledger.saveChecked(ledgerFile);
                }
                journal.setProperty("phase", "COMMITTED");
                replaceJournal(journal);
                plugin.getLogger().info("Logical " + operation + " " + txn + " "
                        + from + " -> " + to + " " + amount + " " + currency
                        + (meal ? " food=" + commodityId : ""));
                if ("fund".equals(operation)) Files.delete(pending);
                return (purchase?"BOUGHT:":sale!=null?"SOLD:":meal ? "FED:" : "salary".equals(operation) ? "PAID:" : "FUNDED:") + amount;
            } catch (Exception ex) {
                boolean locked = prepared || Files.exists(pending);
                plugin.getLogger().warning("Logical transaction " + txn + (locked
                        ? " locked; stop and reconcile before retry: " : " not attempted: ") + ex.getMessage());
                return locked ? "LOCKED" : "UNAVAILABLE";
            }
        }
    }

    boolean acknowledge(UUID txn) { return acknowledge(txn, "meal"); }

    boolean acknowledgeSale(UUID txn){return acknowledge(txn,"sale");}
    boolean acknowledgePurchase(UUID txn){return acknowledge(txn,"purchase");}

    boolean acknowledgeSalary(UUID txn) { return acknowledge(txn, "salary"); }

    private boolean acknowledge(UUID txn, String operation) {
        if (!Bukkit.isPrimaryThread() || txn == null) return false;
        try {
            Properties journal = new Properties();
            try (InputStream in = Files.newInputStream(pending)) { journal.load(in); }
            if (!txn.toString().equals(journal.getProperty("transaction"))
                    || !operation.equals(journal.getProperty("operation"))
                    || !"COMMITTED".equals(journal.getProperty("phase"))) return false;
            if("sale".equals(operation)||"purchase".equals(operation)){
                boolean purchase="purchase".equals(operation);
                String prior=journal.getProperty("lastSale");
                ProduceSale sale=new ProduceSale(journal.getProperty("burgId"),Integer.parseInt(journal.getProperty("quantity")),
                        Long.parseLong(journal.getProperty("gross")),Long.parseLong(journal.getProperty("tax")),
                        Long.parseLong(journal.getProperty("beforeWheat")),Long.parseLong(journal.getProperty("beforeSeeds")),
                        prior.isEmpty()?null:UUID.fromString(prior),journal.getProperty("commodity","wheat"),purchase);
                verifyProduce(UUID.fromString(journal.getProperty(purchase?"to":"from")),UUID.fromString(journal.getProperty(purchase?"from":"to")),
                        journal.getProperty("currency"),sale,txn,true);
            }
            Files.delete(pending);
            return true;
        } catch (Exception ex) {
            plugin.getLogger().severe("Logical transaction acknowledgement failed; transactions paused: " + ex.getMessage());
            return false;
        }
    }

    private static void writeNew(Path path, Properties data) throws IOException {
        try (OutputStream out = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            data.store(out, "Logical trade recovery record; do not delete without reconciliation");
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) { channel.force(true); }
    }

    private void replaceJournal(Properties data) throws IOException {
        Path tmp = Files.createTempFile(pending.getParent(), "logical-trade-", ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                data.store(out, "Logical trade recovery record");
            }
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(tmp, pending, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }
}

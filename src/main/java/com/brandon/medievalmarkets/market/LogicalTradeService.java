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

    boolean isLocked() { return Files.exists(pending); }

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

    private String settle(UUID txn, UUID from, UUID to, String currency, long amount, String commodityId, String operation) {
        boolean meal = commodityId != null;
        if (!isReady() || txn == null || from == null || to == null || from.equals(to)
                || !validCode(currency) || amount <= 0 || amount > MAX_EXACT) return "UNAVAILABLE";
        if (Files.exists(pending)) return "LOCKED";
        synchronized (ledger) {
            boolean prepared = false;
            try {
                long beforeFrom = verifiedBalance(from, currency);
                long beforeTo = verifiedBalance(to, currency);
                int stock = meal ? ledger.stock(to, commodityId) : 0;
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
                if (meal) journal.setProperty("commodity", commodityId);
                journal.setProperty("beforeStock", Integer.toString(stock));
                journal.setProperty("beforeDemand", Integer.toString(meal ? ledger.demand(to, commodityId) : 0));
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
                journal.setProperty("phase", "COMMITTED");
                replaceJournal(journal);
                plugin.getLogger().info("Logical " + operation + " " + txn + " "
                        + from + " -> " + to + " " + amount + " " + currency
                        + (meal ? " food=" + commodityId : ""));
                if ("fund".equals(operation)) Files.delete(pending);
                return (meal ? "FED:" : "salary".equals(operation) ? "PAID:" : "FUNDED:") + amount;
            } catch (Exception ex) {
                boolean locked = prepared || Files.exists(pending);
                plugin.getLogger().warning("Logical transaction " + txn + (locked
                        ? " locked; stop and reconcile before retry: " : " not attempted: ") + ex.getMessage());
                return locked ? "LOCKED" : "UNAVAILABLE";
            }
        }
    }

    boolean acknowledge(UUID txn) { return acknowledge(txn, "meal"); }

    boolean acknowledgeSalary(UUID txn) { return acknowledge(txn, "salary"); }

    private boolean acknowledge(UUID txn, String operation) {
        if (!Bukkit.isPrimaryThread() || txn == null) return false;
        try {
            Properties journal = new Properties();
            try (InputStream in = Files.newInputStream(pending)) { journal.load(in); }
            if (!txn.toString().equals(journal.getProperty("transaction"))
                    || !operation.equals(journal.getProperty("operation"))
                    || !"COMMITTED".equals(journal.getProperty("phase"))) return false;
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

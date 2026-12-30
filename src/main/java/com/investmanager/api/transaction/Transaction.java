package com.investmanager.api.transaction;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.broker.Broker;
import com.investmanager.api.portfolio.Portfolio;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;

@Entity
@org.hibernate.annotations.SQLRestriction("reversed_at IS NULL")
@Table(name = "transactions")
public class Transaction {

    @Column(name = "reversed_at")
    private java.time.OffsetDateTime reversedAt;

    public java.time.OffsetDateTime getReversedAt() { return reversedAt; }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "portfolio_id", nullable = false)
    private Portfolio portfolio;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "asset_id", nullable = false)
    private Asset asset;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "broker_id")
    private Broker broker;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TransactionType type;

    @Column(nullable = false, precision = 19, scale = 8)
    private BigDecimal quantity;

    @Column(name = "unit_price", nullable = false, precision = 19, scale = 8)
    private BigDecimal unitPrice;

    @Column(name = "transaction_date", nullable = false)
    private LocalDate transactionDate;

    // Only used in the chronological read model. Events are never saved as trades.
    @Transient private BigDecimal costChange;
    @Transient private BigDecimal purchaseFlow;

    public static Transaction adjustment(Long eventId, Transaction holding, LocalDate date,
                                         BigDecimal units, BigDecimal cost, BigDecimal flow) {
        var entry = new Transaction(holding.getPortfolio(), holding.getAsset(), TransactionType.CORPORATE,
                units, BigDecimal.ZERO, date);
        entry.id = -eventId;
        entry.costChange = cost;
        entry.purchaseFlow = flow;
        return entry;
    }

    public BigDecimal getCostChange() { return costChange; }
    public BigDecimal getPurchaseFlow() { return purchaseFlow; }
    public static BigDecimal signedQuantity(Transaction entry) {
        return entry.getType() == TransactionType.SELL ? entry.getQuantity().negate() : entry.getQuantity();
    }

    public Transaction() {
    }

    public Broker getBroker() {
        return broker;
    }

    public void setBroker(Broker broker) {
        this.broker = broker;
    }

    public void setPortfolio(Portfolio portfolio) {
        this.portfolio = portfolio;
    }

    public void setAsset(Asset asset) {
        this.asset = asset;
    }

    public void setType(TransactionType type) {
        this.type = type;
    }

    public void setQuantity(BigDecimal quantity) {
        this.quantity = quantity;
    }

    public void setUnitPrice(BigDecimal unitPrice) {
        this.unitPrice = unitPrice;
    }

    public void setTransactionDate(LocalDate transactionDate) {
        this.transactionDate = transactionDate;
    }

    @Column(name = "recorded_ticker", length = 20)
    private String recordedTicker;

    public String getRecordedTicker() { return recordedTicker == null ? (asset == null ? null : asset.getTicker()) : recordedTicker; }
    public void setRecordedTicker(String value) { this.recordedTicker = value; }

    public Long getId() {
        return id;
    }

    public Portfolio getPortfolio() {
        return portfolio;
    }

    public Asset getAsset() {
        return asset;
    }

    public TransactionType getType() {
        return type;
    }

    public BigDecimal getQuantity() {
        return quantity;
    }

    public BigDecimal getUnitPrice() {
        return unitPrice;
    }

    public LocalDate getTransactionDate() {
        return transactionDate;
    }

    public Transaction(
            Portfolio portfolio,
            Asset asset,
            TransactionType type,
            BigDecimal quantity,
            BigDecimal unitPrice,
            LocalDate transactionDate) {

        this.portfolio = portfolio;
        this.asset = asset;
        this.type = type;
        this.quantity = quantity;
        this.unitPrice = unitPrice;
        this.transactionDate = transactionDate;
    }

    public Transaction(
            Portfolio portfolio,
            Asset asset,
            Broker broker,
            TransactionType type,
            BigDecimal quantity,
            BigDecimal unitPrice,
            LocalDate transactionDate) {

        this.portfolio = portfolio;
        this.asset = asset;
        this.broker = broker;
        this.type = type;
        this.quantity = quantity;
        this.unitPrice = unitPrice;
        this.transactionDate = transactionDate;
    }
}

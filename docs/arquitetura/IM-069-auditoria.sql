-- Somente agregados. Não há descrição original nos lançamentos anteriores à IM-069.
BEGIN READ ONLY;
SHOW transaction_read_only;
WITH eventos AS (
  SELECT asset_id, type AS natureza,
         CASE WHEN b3_income_fingerprint IS NULL THEN 'Manual' ELSE 'B3 recebido' END AS origem
  FROM incomes
  UNION ALL
  SELECT asset_id, income_type, CASE WHEN matched_income_id IS NULL THEN 'Previsto aberto' ELSE 'Previsto baixado' END
  FROM b3_expected_incomes
)
SELECT origem, a.type AS classe, natureza, count(*) AS registros,
       count(*) FILTER (WHERE NOT ((a.type='STOCK' AND natureza IN ('JCP','DIVIDEND'))
                           OR (a.type='FII' AND natureza='FII_INCOME'))) AS revisar
FROM eventos e JOIN assets a ON a.id=e.asset_id GROUP BY 1,2,3 ORDER BY 1,2,3;

SELECT count(*) AS acoes_com_rendimento,
       count(*) FILTER (WHERE a.ticker='BBAS3' AND i.payment_date=DATE '2026-09-11') AS caso_indicado,
       count(*) FILTER (WHERE EXISTS (SELECT 1 FROM b3_expected_incomes p WHERE p.matched_income_id=i.id)) AS baixas,
       count(*) FILTER (WHERE EXISTS (SELECT 1 FROM b3_expected_incomes p
              WHERE p.portfolio_id=i.portfolio_id AND p.asset_id=i.asset_id AND p.matched_income_id IS NULL
              AND p.expected_payment_date=i.payment_date AND p.quantity=i.quantity)) AS previsoes_abertas_mesma_chave
FROM incomes i JOIN assets a ON i.asset_id=a.id WHERE i.type='FII_INCOME' AND a.type='STOCK';

SELECT count(*) AS baixas_incompativeis FROM b3_expected_incomes p JOIN incomes i ON i.id=p.matched_income_id
WHERE i.asset_id<>p.asset_id OR i.portfolio_id<>p.portfolio_id OR i.type<>p.income_type;
SELECT count(*) AS grupos_mesmo_credito_tipos_distintos FROM (
    SELECT 1 FROM incomes GROUP BY portfolio_id,asset_id,payment_date,quantity,
       coalesce(imported_credit_amount,amount_per_unit*quantity) HAVING count(DISTINCT type)>1
) grupos;
COMMIT;

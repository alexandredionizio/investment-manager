# IM-069 · Conferência da natureza de proventos da B3

O investidor deve poder conferir o movimento original, o instrumento, a classe e o motivo da sugestão antes de importar. O sistema preserva o valor creditado no extrato, inclusive quando difere do bruto, e mantém previsões separadas de recebimentos.

## Diagnóstico e matriz de decisão

A regra anterior atribuía `FII_INCOME` a qualquer rendimento. A identificação do instrumento ocorria depois. A comparação de possíveis duplicatas e a assinatura do pagamento incluíam o tipo, o que permitia confundir uma alteração de classificação com um novo crédito.

A leitura do Excel continua separada da conciliação. `B3IncomeClassification` normaliza caixa, acentos e espaços para comparar descrições fechadas. O texto da movimentação fica disponível para conferência. A consulta em lote de `AssetRepository` combina o ticker cadastrado e identificadores históricos confirmados em `asset_identifiers`. Um nome parecido ou um sufixo numérico não comprova classe. Um mesmo código ligado a instrumentos diferentes exige análise. O registro de aliases não representa todos os intervalos históricos de vigência e não permite deduzir sucessões societárias.

| Evidência | Ação | FII | ETF e demais classes |
|---|---|---|---|
| Dividendo ou dividendos | Dividendo | Incompatível | Não suportado |
| JCP, JSCP ou juros sobre capital próprio | JCP | Incompatível | Não suportado |
| Rendimento ou rendimentos | Revisão obrigatória | Rendimento de FII | Não suportado |
| Outro movimento ou descrição composta desconhecida | Sem lançamento | Sem lançamento | Sem lançamento |
| Identidade ausente ou ambígua | Bloqueado | Bloqueado | Bloqueado |

Em um recebimento genérico de ação, mantenha **Manter pendente** enquanto não houver comprovante. Se o documento identificar dividendo ou JCP, selecione a opção correspondente. A tela refaz a conciliação, limpa seleções e exige nova confirmação. O backend rejeita uma escolha fora desse caso, inclusive a substituição de um evento explícito por outro tipo. Previsões genéricas de ações ficam bloqueadas para conferência na origem. Uma previsão de FII só recebe a natureza após identificar o fundo.

## Contrato e fluxo

As rotas de importação continuam autenticadas e multipart. O cliente preserva a planilha e a reenvia a cada fase. O limite de seleção é de mil registros por lote nos dois fluxos.

### Conferência e seleção · AJ-18 a AJ-23

Depois de escolher a carteira e conferir o arquivo, use a tabela principal para identificar a linha de origem, o instrumento, o movimento, a natureza, a data e o líquido. O detalhamento original fica recolhido. A interface exibe as datas civis em dd/MM/aaaa e mantém o formato da API. Em telas estreitas, as células de cada linha são agrupadas com rótulos. Os controles de seleção e aceite podem ser acionados com o teclado.

O resumo divide os itens identificados em aptos, bloqueados e possíveis duplicidades, sem contar o mesmo item em mais de um grupo. As revisões pendentes integram os bloqueados. Uma previsão já registrada ou semelhante a um crédito mantém o estado de bloqueio no servidor e aparece no grupo de duplicidades da tela. Uma diferença de valor só entra nos totais apto e selecionado após autorização individual. A seleção coletiva considera apenas os prontos sem divergência. Limpar a seleção revoga o aceite e as autorizações de diferença, mantendo as classificações revisadas. Mudar a carteira ou substituir o arquivo reinicia a conferência.

As respostas de conciliação acrescentam `netAmount` com o valor líquido decimal em texto, proveniente do BigDecimal da planilha. A tela soma inteiros de escala alinhada e arredonda uma única vez para exibir cada total em reais. Os valores previstos permanecem separados dos créditos. Os campos de valor anteriores permanecem disponíveis. O servidor continua lendo o arquivo e validando as decisões no momento da confirmação.

A conciliação de previsões expõe também `assetClass`, `classification` e `duplicate`. Nos dois fluxos, `unit` é uma indicação visual. A consulta em lote de identidades retorna também o nome cadastrado. Somente uma ação com a espécie explícita UNIT, UNITS ou UNT ao final do nome, eventualmente seguida do segmento de listagem reconhecido, recebe o rótulo Unit. Sem essa evidência, a tela mantém Ação. A espécie não é inferida pelo ticker, não há consulta a provedores e a classe financeira permanece STOCK.

| POST | Contrato |
|---|---|
| /api/imports/b3/incomes/preview | O tipo provisório `REVIEW` indica rendimento sem classe confirmada. Eventos desconhecidos ficam nos detalhes ignorados |
| /api/imports/b3/incomes/reconcile | Recebe carteira e arquivo. O campo opcional `reviews` contém JSON com linha, `reviewedType` e `confirmAmountDifference=false`. Retorna classe, situação, sugestão e motivo |
| /api/imports/b3/incomes/commit | Cada entrada de `decisions` pode incluir `reviewedType`. O aceite global e o aceite de eventual diferença continuam obrigatórios |
| /api/imports/b3/expected-incomes/{preview,reconcile,commit} | Mesmas três etapas. O catálogo e a matriz são compartilhados, com `resolvedType` na conciliação. A assinatura da previsão conserva o tipo efetivamente resolvido |

```mermaid
flowchart TD
    A[Movimentação do extrato] --> B{Descrição reconhecida?}
    B -->|Não| C[Exibir entre os ignorados]
    B -->|Sim| D{Identidade única e dados válidos?}
    D -->|Não| E[Bloquear linha]
    D -->|Sim| F{Classe e movimento}
    F -->|Incompatível ou não suportado| E
    F -->|Rendimento de ação| G{Comprovante esclarece a natureza?}
    G -->|Não| H[Manter pendente]
    G -->|Sim| I[Reconciliar escolha explícita]
    F -->|Compatível| J{Possível duplicata?}
    I --> J
    J -->|Sim| E
    J -->|Não| K{Previsão}
    K -->|Ambígua| E
    K -->|Valor diferente| L[Exigir aceite individual]
    K -->|Exata ou ausente| M[Selecionar e confirmar]
    L --> M
    M --> N[Revalidar sob trava da carteira]
    N --> O{Lote íntegro?}
    O -->|Sim| P[Gravar recebimento, decisão e eventual baixa]
    O -->|Não| Q[Reverter toda a transação]
```

- `B3IncomeReconciliationService` compara carteira, instrumento resolvido, data, quantidade e valor com a tolerância anterior de um centavo. Ignora o tipo nessa verificação, inclusive em registros legados, manuais e linhas do mesmo arquivo. Dois eventos realmente distintos com esses mesmos dados exigem conferência. A assinatura de novos recebimentos inclui instituição normalizada e exclui classificação. As assinaturas legadas permanecem intactas.
- `B3IncomeCommitService` verifica o titular, toma a trava da carteira usada pela importação de previsões, relê o arquivo e valida as escolhas. Adquire as travas de ativos em ordem estável. Verifica créditos, compatibilidade, instituição, previsão pendente e autorização de divergência. A baixa condicional precisa afetar exatamente uma previsão. Qualquer falha desfaz o lote.
- `B3IncomeForecastMatcher` usa carteiras e condições de pagamento específicas. O tipo continua sendo parte da correspondência de uma previsão. Uma divergência de natureza não autoriza baixa automática. A V29 cria `b3_income_classification` para registrar linha, movimento, ticker informado, classe, natureza, revisão, autor e horário de novos recebimentos B3. A tabela não recebe preenchimento retrospectivo.
- `B3IncomePreview` exibe o resultado por linha. A tela de proventos e o CSV usam a natureza persistida. Os valores de créditos antigos permanecem iguais e seus rótulos podem continuar inadequados.

## Auditoria e proposta de regularização

Execute [IM-069-auditoria.sql](IM-069-auditoria.sql) com uma conta de leitura. O script abre transação somente leitura, confirma o modo, agrega por origem, classe e tipo e verifica vínculos. A classificação de origem usa a presença da assinatura de recebimento B3. A consulta não lista pessoas, valores, contas ou identificadores individuais. O resultado do levantamento deste lote está no relatório local. Um sinal de incompatibilidade não demonstra se houve dividendo, JCP ou outra natureza.

Para regularização futura, exija o documento original e a autorização específica do responsável pelo produto. Prepare uma prévia por crédito, preservando a referência do documento, a natureza anterior, a proposta, os vínculos de previsão e o efeito nos agrupamentos e exportações. Rejeite alterações concorrentes e duplicatas. Somente após nova aprovação, execute uma correção transacional que mantenha o mesmo lançamento, data, quantidade e valor, registre antes e depois e permita uma operação inversa com as mesmas verificações. Não recrie créditos nem refaça baixas silenciosamente. Essa rotina não faz parte deste lote.

## Homologação e reversão

1. Use uma carteira isolada, uma segunda conta e uma planilha sintética. Inclua dividendos, JCP com acentos e espaços, rendimento de FII, rendimento de ação, um ETF, um código antigo confirmado e um movimento desconhecido.
2. Verifique a matriz. A prévia não deve gravar nada. Tente enviar uma classificação incompatível e uma carteira de outro titular. Confirme que o lote foi recusado.
3. Comprove a natureza do rendimento sintético de ação, escolha a opção na prévia e confira a nova conciliação. Simule previsões exatas, ambíguas, com instituição divergente e com valor diferente. Somente a diferença de valor inequívoca admite autorização específica.
4. Confirme o lote. Compare extrato, recebimentos, previsões pendentes, baixas e CSV. Reenvie o arquivo e tente uma classificação diferente do mesmo crédito. Deve haver apenas um recebimento. Faça uma segunda linha falhar e confirme que a primeira e sua baixa também foram desfeitas.
5. Antes da confirmação, desmarque as linhas ou descarte o arquivo. Após uma gravação válida, não existe estorno automático novo. Para desfazer a homologação, descarte apenas o ambiente de testes. Em uma implantação futura, suspenda a importação afetada antes de qualquer retorno de versão, preserve as tabelas aditivas e exija autorização para intervir em dados financeiros. Não utilize o classificador antigo para reimportar pagamentos.

## Evidência, autorização e saneamento

Cada aba usa a primeira linha para o cabeçalho. Para testar use datas numéricas com formato dd/mm/aaaa ou texto de data no padrão brasileiro. O importador não avalia fórmulas de origem. Se o leitor não puder interpretar uma planilha ou a carteira não pertencer ao solicitante, as rotas de prévia e conciliação retornam um erro de entrada controlado, sem divulgar o conteúdo ou dados do titular. A confirmação refaz a leitura e as verificações. Um lote com decisão incompatível não grava parcialmente.

Uma unit cadastrada como STOCK segue a regra do instrumento cadastrado. A terminação 11 também pode identificar fundo ou ETF. O ticker isolado não comprova a espécie. Movimentos fora da matriz ficam fora da importação e um rendimento genérico de ação exige conferência. Na ausência do documento mantenha a linha pendente. Um crédito idêntico em tipo diferente não autoriza um segundo lançamento. Uma coincidência dentro da tolerância de um centavo requer conferência de ambos os documentos, ainda que as assinaturas sejam distintas.

A V29 cria b3_income_classification com uma linha por novo crédito B3. A chave primária referencia incomes com exclusão em cascata, o ator referencia users, a linha do Excel começa em 2 e a combinação classe e natureza tem restrição de domínio. A tabela preserva movimento, ticker, classe, tipo selecionado, indicação de revisão e hora da classificação. Não preenche lançamentos anteriores e não altera saldos. A V30 limita-se ao histórico de mercado.

Para investigar um legado, use transação de leitura e separe classe, natureza, crédito efetivo, origem, previsão aberta e baixa correspondente. Não deduza a descrição original por um rótulo antigo. Relatórios com valores, identificadores e extratos permanecem privados. Em eventual saneamento futuro, conferir evidências por evento, simular antes e depois e exigir aceite do responsável. Manter ID, assinatura, valor e datas. Revalidar sob trava e registrar operação compensatória para reversão. Esta entrega não implementa alteração em massa.

# IM-070 · Histórico de mercado

O menu **Histórico de mercado** permite que um administrador confira, ative e restaure fechamentos anuais da B3 sem reiniciar a aplicação. A atualização é manual. Use a [página de cotações históricas da B3](https://www.b3.com.br/pt_br/market-data-e-indices/servicos-de-dados/market-data/historico/mercado-a-vista/cotacoes-historicas/).

## Configuração para homologação

1. Prepare uma instância de homologação com PostgreSQL 17 isolado. Deixe o Flyway aplicar as migrações. A V28 cria o catálogo, a atividade administrativa e a permissão. Não há concessão padrão.
2. Um operador autorizado do banco deve conferir a identidade do administrador e atribuir somente a ele a coluna `users.cotahist_admin`. Exemplo parametrizado para o ambiente de homologação, após conferir a conta e a autorização do responsável pelo ambiente.

   ```sql
   UPDATE users SET cotahist_admin = :conceder
   WHERE id = :usuario_aprovado AND email_verified = true;
   ```

   Exija exatamente uma conta afetada. Use o booleano verdadeiro para conceder e falso para revogar. Não há endpoint de autoconcessão. O filtro JWT relê a conta e atribui a autoridade `COTAHIST_ADMIN` em cada requisição. Recarregue a tela para refletir a permissão no menu. O responsável fica registrado no banco. O cliente não recebe nomes de usuários ou e-mails.
3. Use um volume persistente exclusivo e gravável em `investment.market-data.cotahist-directory` (padrão `data/cotahist`). Restrinja escrita ao serviço e preserve o volume junto com os backups do banco. Os uploads usam `versions/` no mesmo volume, com suporte a movimentação atômica. Reserve espaço para cada versão e para um arquivo temporário. Ajuste também o limite e o tempo do proxy HTTP.
4. Os limites abaixo pertencem ao prefixo `investment.cotahist.`. O upload usa o corpo binário da requisição. Os limites dos formulários de planilhas permanecem inalterados.

| Propriedade | Padrão | Efeito |
|---|---:|---|
| bytes | 268435456 | Máximo compactado, 256 MiB |
| expanded | 2000000000 | Máximo após expansão |
| records | 8000000 | Linhas de detalhe |
| entries | 1 | Teto de entradas. O layout aceita exatamente um TXT anual |
| symbols | 2048 | Limite de códigos selecionados por prévia |
| close | 18:00 | Início da espera de publicação |
| preview-seconds | 1200 | Validade da prévia a partir da conclusão da análise |
| publication | 22:00 | Horário a partir do qual o fechamento de hoje é esperado |

Os horários são parâmetros operacionais de homologação em São Paulo. Valide-os com a rotina de publicação vigente. O indicador administrativo usa o calendário B3 e as observações confirmadas. A regra de vencimento usada no cálculo de rentabilidade permanece inalterada.

## API e componentes

`Header` e `CotahistPage` usam a API autenticada. `GET /api/v1/permissions/cotahist` devolve o booleano do menu. Todas as rotas abaixo exigem a autoridade administrativa no Spring Security e usam o prefixo `/api/v1/admin/cotahist`.

| Método e caminho | Efeito |
|---|---|
| GET na raiz | Versões, cobertura, limite, atividade recente e prévia pendente do próprio operador |
| POST /{ano}/preview?name={nome} | Envio manual do ZIP como `application/zip` |
| POST /{ano}/verify/{key} | Verificar integridade a partir do arquivo disponível ou do corpo ZIP com parâmetro name |
| POST /{ano}/restore/{key} | Prévia de restauração da versão inativa do catálogo |
| GET /jobs/{id} | Consulta do andamento e das diferenças |
| POST /jobs/{id}/confirm | Confirmação explícita com `{"confirmed":true}` |
| DELETE /jobs/{id} | Descarta a prévia sem remover versões |

O identificador de trabalho pertence ao operador autenticado. O servidor restringe a uma prévia ou operação em andamento por processo. A prévia expira após 20 minutos. A reserva evita duas confirmações do mesmo trabalho. Não altere o ZIP local à mão durante o processo.

```mermaid
sequenceDiagram
    actor A as Administrador
    participant UI as CotahistPage
    participant API as CotahistAdminController
    participant V as CotahistValidator
    participant DB as PostgreSQL
    participant H as CotahistArchiveService
    A->>UI: Seleciona o ano e o ZIP
    UI->>API: Envia bytes com JWT
    API->>API: Limita, grava temporário e calcula SHA-256
    API-->>UI: Identificador de acompanhamento
    API->>V: Confere ZIP, CRC, registros e pregões
    API->>DB: Consulta versão ativa e séries
    UI->>API: Consulta andamento
    API-->>UI: Diferenças e impedimentos
    A->>UI: Confirma a troca
    UI->>API: Confirma o mesmo trabalho
    API->>API: Verifica conteúdo e materializa ZIP imutável
    API->>DB: Trava o ano e revalida a base
    alt gravação integral
        DB-->>API: Commit de séries, seleção e auditoria
        API->>H: Renova calendário e cache do ano
        API-->>UI: Concluído
    else falha
        DB-->>API: Rollback
        API-->>UI: Falha, versão anterior mantida
    end
```

## Integridade e recuperação

- `CotahistValidator` limita o diretório central, verifica a entrada local, a contagem, o CRC, o TXT, o ano, a geração, o trailer, os campos numéricos e o fator. A leitura tem memória limitada por bloco e linha. Aceita o caso observado de texto UTF-8 com mais de 245 bytes que represente 245 caracteres. O preço de fechamento à vista usa a mesma rotina decimal do leitor legado.
- Os pregões usam as observações de mercado à vista. As séries e diferenças por instrumento abrangem os códigos já extraídos no ano e os instrumentos B3 de operações não estornadas. A prévia não incorpora o mercado inteiro em memória. Ativos sem preço ficam sem cotação. Um registro ausente, perda de pregão ou conflito bloqueia uma importação normal. Correções e lacunas exigem conferência. A reversão expõe as perdas antes da troca.
- `CotahistCatalog` usa o catálogo `cotahist_versions`, com índice único parcial de versão ativa por ano e hash único quando conhecido. A V28 agrupa marcadores legados pelo ano, data de modificação e tamanho. Inicialmente seleciona o grupo com importação mais recente, desempatando pelo último marcador. Audite essa escolha em bases com atualizações manuais fora de ordem. Não atribui autor nem hash retrospectivo. Novas versões usam sequência negativa para evitar colisão com o marcador de tempo legado.
- A ativação usa trava transacional por ano, comparação da base e persistência em lotes pelo `CotahistQuoteStore`. `cotahist_activity` registra o operador, o momento, o resultado e a causa tratada de falhas. A seleção no PostgreSQL é a referência no reinício. Em falha anterior ao commit, um ZIP já movido pode permanecer sem referência e ser reaproveitado após verificação do digest. A recuperação da V30 só elimina o temporário identificado pela operação interrompida. Um temporário anterior à V30 exige conferência manual com a aplicação parada. Nunca promover um arquivo por data ou nome.
- A configuração validada usa uma instância de API. O trabalho assíncrono reside no processo. Uma interrupção exige nova prévia. Não há coordenação distribuída de sessões de prévia ou propagação de cache entre réplicas. Quando faltar o ZIP, confira o aviso e restaure exatamente os bytes do backup verificado. As séries persistidas da versão escolhida continuam consultáveis. Um legado sem arquivo oferece apenas as séries salvas. Nenhum outro ZIP deve preencher a lacuna.
- `CotahistArchiveService` renova apenas o ano afetado após o commit. `DashboardMarket` consulta a última observação e `HistoricalQuoteService` prioriza os pontos locais. O Redis histórico contém séries do provedor externo, separadas dos pontos locais. O calendário compartilhado atende a verificação de cobertura e o IBOV. O sincronizador compara a lista atual de datas ausentes antes de aceitar a espera da V27. CDI e franquias da V26 permanecem independentes.

## Roteiro de aceite e reversão

1. **AC01**. Em ambiente descartável, compare os acessos anônimo, comum e autorizado. Verifique 401, 403 e acesso administrativo. Recuse ZIP truncado, entrada fora da raiz, data inválida, fator nulo e ano divergente. Confira que o ano ativo permaneceu igual.
2. **AC02**. Reenvie um ZIP já administrado com outro nome e outra data local. Verifique a mensagem informativa de histórico já atualizado. Gere um conteúdo válido distinto de mesmo tamanho e confira que chega à prévia. Preserve o original.
3. **AC03**. Sobre uma cópia isolada com os mesmos instrumentos, confira extremos, pregões, ativos, ausências e diferenças por código e data. Teste um fechamento corrigido e uma remoção. A remoção deve bloquear. Descarte e confirme que o Dashboard continua lendo a base anterior.
4. **AC04**. Envie o arquivo válido, abra o Dashboard durante a validação e tente um segundo envio. Confirme explicitamente. Confira séries e calendário no primeiro acesso posterior. Simule falha de persistência somente no banco temporário e verifique a manutenção do estado anterior.
5. **AC05**. No histórico, selecione **Restaurar versão**. Confira o impacto, autorize a troca, confirme e reinicie a instância isolada. Compare os preços e os pregões. Para desfazer a restauração, repita com a versão mais nova. A atividade deve conter ambas as ações. Nenhum lançamento financeiro participa dessa transação.
6. **AC06**. Use relógio controlado em dia útil antes do fechamento, na janela de publicação, depois dela, em feriado e no fim de semana. Simule um pregão interno ausente e um ano sem dados. Verifique os cinco estados e a próxima data esperada.

## Integridade, atividade e recuperação após a V30

A atualização requer V28 e V30. A V30 adiciona a situação de integridade em cotahist_versions. Na cotahist_activity, guarda operation_id, chave da versão, quantidade afetada, código, gravidade e indicador de encerramento. Um índice por operação atende a recuperação e um índice único parcial impede dois encerramentos do mesmo trabalho. Os campos novos são opcionais para o acervo. Nenhum hash é atribuído pela migração. Planeje janela para os bloqueios breves de ALTER TABLE e a criação dos índices. Faça cópia consistente do volume e do banco antes de uma implantação autorizada.

**Verificar integridade** confere a versão da linha. Com um ZIP selecionado, a ação usa a cópia enviada em vez da cópia local. O servidor valida o conteúdo em arquivo temporário, compara tamanho, ano, todos os instrumentos marcados, conjunto de datas, fechamentos decimais e cobertura. Exige evidência positiva de preços. Nos exemplares de 2020 a 2024 o trailer inclui as duas linhas de controle. Nesse intervalo o leitor também reconhece a convenção de contar apenas detalhes. Fora dele exige a contagem de detalhes. Um arquivo mais curto ou divergente não substitui os dados persistidos.

O servidor publica a cópia pelo SHA-256 antes de vincular o hash. Sob trava do ano, relê as séries e verifica a identidade anterior. Uma divergência registra o resultado e preserva a seleção. Uma nova conferência consistente pode resolvê-la. A data de importação não é reescrita. Uma versão de origem legada continua identificada como tal. O hash comprova os bytes conferidos e sua compatibilidade com as séries armazenadas. Não constitui assinatura de autenticidade da B3 nem prova retrospectiva sobre instrumentos que nunca foram importados. O painel indica a última verificação e testa a presença e o tamanho do arquivo, sem recalcular todos os hashes a cada acesso.

O painel consolida apenas as ativas. Uma consulta agregada busca as coberturas de todas as versões, sem transferir preços para o navegador. A contagem de ativos considera códigos com cotação. A atividade mostra os eventos do ano entre os cem mais recentes. O banco preserva a trilha completa. O identificador numérico do operador só aparece para administradores. A contagem da prévia representa diferenças, a da ativação representa os pontos da versão publicada e a da verificação representa os pontos conferidos. Uma repetição da ativa produz IDENTICAL, nível INFO, sem troca ou recarga de séries. Um arquivo inativo já conhecido orienta a restaurar.

| Estado da tela | Interpretação em America/Sao_Paulo |
|---|---|
| Sem histórico disponível | Não há pregões gravados para a seleção |
| Cobertura incompleta | Há lacunas internas até a última data observada |
| Desatualizado | Falta um pregão já esperado |
| Aguardando publicação | Cobertura anterior em dia e janela configurada de fechamento até publicação |
| Atualizado | Datas esperadas cobertas |

O cálculo respeita feriados, finais de semana e observações positivas. A janela é uma regra operacional, sem consulta sobre publicação efetiva na B3. O formulário vincula o aceite ao trabalho aberto. Um descarte ou expiração encerra a prévia. A API recusa confirmação fora da validade mesmo que a aba tenha ficado suspensa. Se a sessão expirar, entre novamente, consulte o histórico e revise uma eventual prévia pendente antes de autorizar.

**Recuperação em instância única.** O início fica durável antes da cópia. O evento final de sucesso participa da transação que publica a versão. Ao ficar pronta, a instância procura operações sem desfecho, remove somente upload-UUID.part do trabalho e grava RECOVERED. Não promove órfãos, não apaga ZIPs publicados e não reaplica confirmações. Verifique a versão ativa, o último pregão e o histórico. Em interrupção anterior ao commit, gere outra prévia. Um ZIP pelo mesmo hash pode ser reaproveitado após conferir os bytes. Se o commit já ocorreu, a seleção persistida rege a leitura. Nunca execute dois processos de administração sobre o mesmo banco ou volume. Uma implantação distribuída exigiria coordenação de propriedade e invalidação entre instâncias.

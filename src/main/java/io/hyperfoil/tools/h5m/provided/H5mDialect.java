package io.hyperfoil.tools.h5m.provided;

import org.eclipse.microprofile.config.ConfigProvider;
import java.util.Optional;
import org.hibernate.community.dialect.SQLiteDialect;
import org.hibernate.dialect.Dialect;
import org.hibernate.dialect.PostgreSQLDialect;
import org.hibernate.engine.jdbc.dialect.spi.DialectResolutionInfo;

/**
 * Hibernate dialect that delegates to either {@link SQLiteDialect} or {@link PostgreSQLDialect}
 * based on the JDBC URL configured at runtime.
 * <p>
 * Since {@code quarkus.datasource.db-kind} is a build-time property, Quarkus locks the dialect
 * at build time. This wrapper is set via {@code quarkus.hibernate-orm.dialect} and resolves the
 * actual dialect at application startup from the JDBC URL.
 */
@SuppressWarnings({"deprecation", "removal"})
public class H5mDialect extends Dialect {

    private static final ThreadLocal<Dialect> CONSTRUCTING = new ThreadLocal<>();

    private final Dialect delegate;

    public H5mDialect(DialectResolutionInfo info) {
        super(createDelegate(info));
        delegate = CONSTRUCTING.get();
        CONSTRUCTING.remove();
    }

    private static boolean isSQLite() {
        Optional<String> url = ConfigProvider.getConfig().getOptionalValue("quarkus.datasource.jdbc.url", String.class);
        return url.isPresent() && url.get().startsWith("jdbc:sqlite:");
    }

    private static DialectResolutionInfo createDelegate(DialectResolutionInfo info) {
        CONSTRUCTING.set(isSQLite() ? new SQLiteDialect(info) : new PostgreSQLDialect(info));
        return info;
    }

    private Dialect d() {
        Dialect d = delegate;
        return d != null ? d : CONSTRUCTING.get();
    }

    /** Delegates a protected Dialect method (not callable on a foreign instance in Java). */
    @SuppressWarnings("unchecked")
    private <T> T invoke(String name, Class<?>[] paramTypes, Object... args) {
        try {
            java.lang.reflect.Method m = Dialect.class.getDeclaredMethod(name, paramTypes);
            m.setAccessible(true);
            return (T) m.invoke(d(), args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new RuntimeException(cause);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- generated delegate methods ---

    @Override public boolean acceptsJdbcKeyword(java.lang.String a0) { return d().acceptsJdbcKeyword(a0); }
    @Override public java.lang.String addColumnPrefix() { return d().addColumnPrefix(); }
    @Override public java.lang.String addColumnSuffix() { return d().addColumnSuffix(); }
    @Override public boolean addPartitionKeyToPrimaryKey() { return d().addPartitionKeyToPrimaryKey(); }
    @Override public java.lang.String alterColumnType(org.hibernate.dialect.schema.spi.AlterColumnTypeRequest a0) { return d().alterColumnType(a0); }
    @Override public java.lang.String alterTableCommand(java.lang.String a0, org.hibernate.dialect.schema.spi.ExistenceCheckPlacement a1) { return d().alterTableCommand(a0, a1); }
    @Override public void appendArrayLiteral(org.hibernate.sql.spi.SqlAppender a0, java.lang.Object[] a1, org.hibernate.type.descriptor.jdbc.JdbcLiteralFormatter<java.lang.Object> a2, org.hibernate.type.descriptor.WrapperOptions a3) { d().appendArrayLiteral(a0, a1, a2, a3); }
    @Override public void appendBinaryLiteral(org.hibernate.sql.spi.SqlAppender a0, byte[] a1) { d().appendBinaryLiteral(a0, a1); }
    @Override public void appendBooleanValueString(org.hibernate.sql.spi.SqlAppender a0, boolean a1) { d().appendBooleanValueString(a0, a1); }
    @Override public void appendDateTimeLiteral(org.hibernate.sql.spi.SqlAppender a0, java.time.temporal.TemporalAccessor a1, jakarta.persistence.TemporalType a2, java.util.TimeZone a3) { d().appendDateTimeLiteral(a0, a1, a2, a3); }
    @Override public void appendDateTimeLiteral(org.hibernate.sql.spi.SqlAppender a0, java.util.Calendar a1, jakarta.persistence.TemporalType a2, java.util.TimeZone a3) { d().appendDateTimeLiteral(a0, a1, a2, a3); }
    @Override public void appendDateTimeLiteral(org.hibernate.sql.spi.SqlAppender a0, java.util.Date a1, jakarta.persistence.TemporalType a2, java.util.TimeZone a3) { d().appendDateTimeLiteral(a0, a1, a2, a3); }
    @Override public void appendDefinition(org.hibernate.sql.spi.SqlAppender a0, org.hibernate.dialect.schema.spi.ColumnDefinitionRequest a1) { d().appendDefinition(a0, a1); }
    @Override public void appendIntervalLiteral(org.hibernate.sql.spi.SqlAppender a0, java.time.Duration a1) { d().appendIntervalLiteral(a0, a1); }
    @Override public void appendIntervalLiteral(org.hibernate.sql.spi.SqlAppender a0, java.time.temporal.TemporalAmount a1) { d().appendIntervalLiteral(a0, a1); }
    @Override public void appendLiteral(org.hibernate.sql.spi.SqlAppender a0, java.lang.String a1) { d().appendLiteral(a0, a1); }
    @Override public void appendLiteralContent(org.hibernate.sql.spi.SqlAppender a0, java.lang.String a1) { d().appendLiteralContent(a0, a1); }
    @Override public void appendUUIDLiteral(org.hibernate.sql.spi.SqlAppender a0, java.util.UUID a1) { d().appendUUIDLiteral(a0, a1); }
    @Override public void augmentPhysicalTableTypes(java.util.List<java.lang.String> a0) { d().augmentPhysicalTableTypes(a0); }
    @Override public void augmentRecognizedTableTypes(java.util.List<java.lang.String> a0) { d().augmentRecognizedTableTypes(a0); }
    @Override public org.hibernate.engine.jdbc.env.spi.IdentifierHelper buildIdentifierHelper(org.hibernate.dialect.identifier.spi.IdentifierHelperBuildRequest a0) { return d().buildIdentifierHelper(a0); }
    @Override public org.hibernate.exception.spi.SQLExceptionConversionDelegate buildSQLExceptionConversionDelegate() { return d().buildSQLExceptionConversionDelegate(); }
    @Override public java.lang.String castPattern(org.hibernate.query.sqm.CastType a0, org.hibernate.query.sqm.CastType a1) { return d().castPattern(a0, a1); }
    @Override public boolean causesRollback(java.sql.SQLException a0) { return d().causesRollback(a0); }
    @Override public char closeQuote() { return d().closeQuote(); }
    @Override public org.hibernate.dialect.schema.spi.ConstraintControlMode constraintControlMode() { return d().constraintControlMode(); }
    @Override public void contributeTypes(org.hibernate.boot.model.TypeContributions a0, org.hibernate.service.ServiceRegistry a1) { d().contributeTypes(a0, a1); }
    @Override public java.lang.String createCommand(org.hibernate.dialect.schema.spi.IndexDdlRequest a0) { return d().createCommand(a0); }
    @Override public org.hibernate.sql.spi.mutation.MutationOperation createOptionalTableUpdateOperation(org.hibernate.dialect.sql.ast.spi.OptionalTableUpdateOperationRequest a0) { return d().createOptionalTableUpdateOperation(a0); }
    @Override public java.lang.String createTableCommand(org.hibernate.dialect.schema.spi.TableCreationKind a0) { return d().createTableCommand(a0); }
    @Override public java.lang.String createTail(org.hibernate.dialect.schema.spi.IndexDdlRequest a0) { return d().createTail(a0); }
    @Override public org.hibernate.ScrollMode defaultScrollMode() { return d().defaultScrollMode(); }
    @Override public org.hibernate.dialect.DatabaseVersion determineDatabaseVersion(org.hibernate.engine.jdbc.dialect.spi.DialectResolutionInfo a0) { return d().determineDatabaseVersion(a0); }
    @Override public java.util.List<java.lang.String> disableCommands() { return d().disableCommands(); }
    @Override public java.util.List<java.lang.String> disableConstraintCommands(org.hibernate.dialect.schema.spi.ConstraintControlRequest a0) { return d().disableConstraintCommands(a0); }
    @Override public java.util.List<java.lang.String> enableCommands() { return d().enableCommands(); }
    @Override public java.util.List<java.lang.String> enableConstraintCommands(org.hibernate.dialect.schema.spi.ConstraintControlRequest a0) { return d().enableConstraintCommands(a0); }
    @Override public boolean equivalentTypes(int a0, int a1) { return d().equivalentTypes(a0, a1); }
    @Override public java.lang.String extractPattern(org.hibernate.query.common.TemporalUnit a0) { return d().extractPattern(a0); }
    @Override public long fractionalSecondPrecisionInNanos() { return d().fractionalSecondPrecisionInNanos(); }
    @Override public org.hibernate.dialect.aggregate.spi.AggregateSupport getAggregateSupport() { return d().getAggregateSupport(); }
    @Override public org.hibernate.dialect.schema.spi.AlterTableSupport getAlterTableSupport() { return d().getAlterTableSupport(); }
    @Override public org.hibernate.dialect.array.spi.ArraySupport getArraySupport() { return d().getArraySupport(); }
    @Override public java.lang.String getArrayTypeName(java.lang.String a0, java.lang.String a1, java.lang.Integer a2) { return d().getArrayTypeName(a0, a1, a2); }
    @Override public org.hibernate.loader.ast.spi.MultiKeyLoadSizingStrategy getBatchLoadSizingStrategy() { return d().getBatchLoadSizingStrategy(); }
    @Override public org.hibernate.procedure.spi.CallableStatementSupport getCallableStatementSupport() { return d().getCallableStatementSupport(); }
    @Override public java.lang.String getCatalogSeparator() { return d().getCatalogSeparator(); }
    @Override public org.hibernate.dialect.constraint.spi.CheckConstraintSupport getCheckConstraintSupport() { return d().getCheckConstraintSupport(); }
    @Override public org.hibernate.dialect.jdbc.spi.ColumnAliasExtractor getColumnAliasExtractor() { return d().getColumnAliasExtractor(); }
    @Override public org.hibernate.dialect.schema.spi.ColumnDefinitionSupport getColumnDefinitionSupport() { return d().getColumnDefinitionSupport(); }
    @Override public org.hibernate.dialect.schema.spi.ConstraintControlSupport getConstraintControlSupport() { return d().getConstraintControlSupport(); }
    @Override public org.hibernate.dialect.sql.ast.spi.CteSupport getCteSupport() { return d().getCteSupport(); }
    @Override public org.hibernate.dialect.temporaltype.spi.CurrentTemporalSupport getCurrentTemporalSupport() { return d().getCurrentTemporalSupport(); }
    @Override public java.lang.String getDefaultOrdinalityColumnName() { return d().getDefaultOrdinalityColumnName(); }
    @Override public java.util.Properties getDefaultProperties() { return d().getDefaultProperties(); }
    @Override public org.hibernate.dialect.type.spi.DirectJavaTimeJdbcSupport getDirectJavaTimeJdbcSupport() { return d().getDirectJavaTimeJdbcSupport(); }
    @Override public org.hibernate.dialect.sql.ast.spi.DmlTargetColumnQualifierSupport getDmlTargetColumnQualifierSupport() { return d().getDmlTargetColumnQualifierSupport(); }
    @Override public org.hibernate.dialect.lock.spi.EntityLockingStrategyFactory getEntityLockingStrategyFactory() { return d().getEntityLockingStrategyFactory(); }
    @Override public org.hibernate.dialect.type.spi.EnumSupport getEnumSupport() { return d().getEnumSupport(); }
    @Override public org.hibernate.dialect.function.spi.ExpressionCoercionSupport getExpressionCoercionSupport() { return d().getExpressionCoercionSupport(); }
    @Override public org.hibernate.dialect.sql.ast.spi.FetchClauseSupport getFetchClauseSupport() { return d().getFetchClauseSupport(); }
    @Override public org.hibernate.tool.schema.spi.Exporter<org.hibernate.mapping.ForeignKey> getForeignKeyExporter() { return d().getForeignKeyExporter(); }
    @Override public org.hibernate.dialect.constraint.spi.ForeignKeySupport getForeignKeySupport() { return d().getForeignKeySupport(); }
    @Override public org.hibernate.dialect.aggregate.spi.FunctionalDependencyAnalysisSupport getFunctionalDependencyAnalysisSupport() { return d().getFunctionalDependencyAnalysisSupport(); }
    @Override public org.hibernate.dialect.generated.spi.GeneratedValuesSupport getGeneratedValuesSupport() { return d().getGeneratedValuesSupport(); }
    @Override public org.hibernate.dialect.temptable.spi.TemporaryTableStrategy getGlobalTemporaryTableStrategy() { return d().getGlobalTemporaryTableStrategy(); }
    @Override public org.hibernate.dialect.identifier.spi.IdentifierSupport getIdentifierSupport() { return d().getIdentifierSupport(); }
    @Override public org.hibernate.dialect.identity.spi.IdentityColumnSupport getIdentityColumnSupport() { return d().getIdentityColumnSupport(); }
    @Override public org.hibernate.dialect.schema.spi.IfExistsSupport getIfExistsSupport() { return d().getIfExistsSupport(); }
    @Override public org.hibernate.dialect.schema.spi.IndexDdlSupport getIndexDdlSupport() { return d().getIndexDdlSupport(); }
    @Override public org.hibernate.tool.schema.spi.Exporter<org.hibernate.mapping.Index> getIndexExporter() { return d().getIndexExporter(); }
    @Override public org.hibernate.tool.schema.extract.spi.InformationExtractor getInformationExtractor(org.hibernate.tool.schema.extract.spi.ExtractionContext a0) { return d().getInformationExtractor(a0); }
    @Override public org.hibernate.dialect.jdbc.spi.JdbcMetadataOverrides getJdbcMetadataOverrides() { return d().getJdbcMetadataOverrides(); }
    @Override public org.hibernate.dialect.identifier.spi.KeywordSupport getKeywordSupport() { return d().getKeywordSupport(); }
    @Override public org.hibernate.dialect.pagination.spi.LimitHandler getLimitHandler() { return d().getLimitHandler(); }
    @Override public org.hibernate.dialect.literal.spi.LiteralSupport getLiteralSupport() { return d().getLiteralSupport(); }
    @Override public org.hibernate.dialect.jdbc.spi.LobMergeStrategy getLobMergeStrategy() { return d().getLobMergeStrategy(); }
    @Override public org.hibernate.dialect.lob.spi.LobSupport getLobSupport() { return d().getLobSupport(); }
    @Override public org.hibernate.dialect.temptable.spi.TemporaryTableStrategy getLocalTemporaryTableStrategy() { return d().getLocalTemporaryTableStrategy(); }
    @Override public org.hibernate.dialect.lock.spi.LockingClauseStrategy getLockingClauseStrategy(org.hibernate.sql.ast.spi.query.select.QuerySpec a0, org.hibernate.LockOptions a1) { return d().getLockingClauseStrategy(a0, a1); }
    @Override public org.hibernate.dialect.lock.spi.LockingSupport getLockingSupport() { return d().getLockingSupport(); }
    @Override public java.lang.String getLowercaseFunction() { return d().getLowercaseFunction(); }
    @Override public int getMaxAliasLength() { return d().getMaxAliasLength(); }
    @Override public int getMaxIdentifierLength() { return d().getMaxIdentifierLength(); }
    @Override public org.hibernate.loader.ast.spi.MultiKeyLoadSizingStrategy getMultiKeyLoadSizingStrategy() { return d().getMultiKeyLoadSizingStrategy(); }
    @Override public org.hibernate.dialect.mutation.spi.MultiTableMutationSupport getMultiTableMutationSupport() { return d().getMultiTableMutationSupport(); }
    @Override public org.hibernate.dialect.sql.ast.spi.MutationSyntaxSupport getMutationSyntaxSupport() { return d().getMutationSyntaxSupport(); }
    @Override public org.hibernate.engine.jdbc.env.spi.NameQualifierSupport getNameQualifierSupport() { return d().getNameQualifierSupport(); }
    @Override public org.hibernate.dialect.namespace.spi.NamespaceSupport getNamespaceSupport() { return d().getNamespaceSupport(); }
    @Override public org.hibernate.dialect.type.spi.NationalizationSupport getNationalizationSupport() { return d().getNationalizationSupport(); }
    @Override public org.hibernate.sql.spi.ParameterMarkerStrategy getNativeParameterMarkerStrategy() { return d().getNativeParameterMarkerStrategy(); }
    @Override public jakarta.persistence.GenerationType getNativeValueGenerationStrategy() { return d().getNativeValueGenerationStrategy(); }
    @Override public org.hibernate.dialect.sql.ast.spi.NullOrderingSupport getNullOrderingSupport() { return d().getNullOrderingSupport(); }
    @Override public org.hibernate.dialect.type.spi.ObjectNullBindingStrategy getObjectNullBindingStrategy() { return d().getObjectNullBindingStrategy(); }
    @Override public org.hibernate.dialect.jdbc.spi.ParameterLimits getParameterLimits() { return d().getParameterLimits(); }
    @Override public org.hibernate.dialect.temptable.spi.TemporaryTableStrategy getPersistentTemporaryTableStrategy() { return d().getPersistentTemporaryTableStrategy(); }
    @Override public org.hibernate.dialect.sql.ast.spi.PredicateSupport getPredicateSupport() { return d().getPredicateSupport(); }
    @Override public int getPreferredSqlTypeCodeForArray() { return d().getPreferredSqlTypeCodeForArray(); }
    @Override public int getPreferredSqlTypeCodeForBoolean() { return d().getPreferredSqlTypeCodeForBoolean(); }
    @Override public org.hibernate.dialect.queryhint.spi.QueryHintPlacement getQueryHintPlacement() { return d().getQueryHintPlacement(); }
    @Override public java.lang.String getQueryHintString(java.lang.String a0, java.lang.String a1) { return d().getQueryHintString(a0, a1); }
    @Override public java.lang.String getQueryHintString(java.lang.String a0, java.util.List<java.lang.String> a1) { return d().getQueryHintString(a0, a1); }
    @Override public org.hibernate.engine.jdbc.cursor.spi.RefCursorSupportFactory getRefCursorSupportFactory() { return d().getRefCursorSupportFactory(); }
    @Override public org.hibernate.dialect.rowid.spi.RowIdSupport getRowIdSupport() { return d().getRowIdSupport(); }
    @Override public org.hibernate.dialect.rowsecurity.spi.RowLevelSecurity getRowLevelSecurity() { return d().getRowLevelSecurity(); }
    @Override public org.hibernate.dialect.sql.ast.spi.RowValueSupport getRowValueSupport() { return d().getRowValueSupport(); }
    @Override public org.hibernate.dialect.schema.spi.SchemaCommentSupport getSchemaCommentSupport() { return d().getSchemaCommentSupport(); }
    @Override public org.hibernate.dialect.schema.spi.SchemaDropSupport getSchemaDropSupport() { return d().getSchemaDropSupport(); }
    @Override public org.hibernate.engine.jdbc.env.spi.SchemaNameResolver getSchemaNameResolver() { return d().getSchemaNameResolver(); }
    @Override public java.lang.String getSelectClauseNullString(org.hibernate.metamodel.mapping.SqlTypedMapping a0, org.hibernate.type.spi.TypeConfiguration a1) { return d().getSelectClauseNullString(a0, a1); }
    @Override public org.hibernate.tool.schema.spi.Exporter<org.hibernate.boot.model.relational.Sequence> getSequenceExporter() { return d().getSequenceExporter(); }
    @Override public org.hibernate.tool.schema.extract.spi.SequenceInformationExtractor getSequenceInformationExtractor() { return d().getSequenceInformationExtractor(); }
    @Override public org.hibernate.dialect.sequence.spi.SequenceSupport getSequenceSupport() { return d().getSequenceSupport(); }
    @Override public org.hibernate.dialect.sql.ast.spi.SetOperationSupport getSetOperationSupport() { return d().getSetOperationSupport(); }
    @Override public java.lang.String getSetOperatorSqlString(org.hibernate.query.sqm.SetOperator a0) { return d().getSetOperatorSqlString(a0); }
    @Override public org.hibernate.dialect.sql.ast.spi.SingleRowTableSupport getSingleRowTableSupport() { return d().getSingleRowTableSupport(); }
    @Override public org.hibernate.dialect.type.spi.SizeStrategy getSizeStrategy() { return d().getSizeStrategy(); }
    @Override public org.hibernate.dialect.sql.ast.spi.SqlAstTranslatorFactory getSqlAstTranslatorFactory() { return d().getSqlAstTranslatorFactory(); }
    @Override public org.hibernate.dialect.type.spi.StringValueSemantics getStringValueSemantics() { return d().getStringValueSemantics(); }
    @Override public org.hibernate.dialect.sql.ast.spi.SubquerySupport getSubquerySupport() { return d().getSubquerySupport(); }
    @Override public org.hibernate.dialect.sql.ast.spi.SyntheticTableGroupSupport getSyntheticTableGroupSupport() { return d().getSyntheticTableGroupSupport(); }
    @Override public org.hibernate.dialect.schema.spi.TableCleaner getTableCleaner() { return d().getTableCleaner(); }
    @Override public org.hibernate.dialect.schema.spi.TableCreationSupport getTableCreationSupport() { return d().getTableCreationSupport(); }
    @Override public org.hibernate.tool.schema.spi.Exporter<org.hibernate.mapping.Table> getTableExporter() { return d().getTableExporter(); }
    @Override public org.hibernate.dialect.schema.spi.TableMigrator getTableMigrator() { return d().getTableMigrator(); }
    @Override public org.hibernate.dialect.temporaltype.spi.TemporalFormatSupport getTemporalFormatSupport() { return d().getTemporalFormatSupport(); }
    @Override public org.hibernate.dialect.temporaltype.spi.TemporalOperationSupport getTemporalOperationSupport() { return d().getTemporalOperationSupport(); }
    @Override public org.hibernate.dialect.temporal.spi.TemporalTableSupport getTemporalTableSupport() { return d().getTemporalTableSupport(); }
    @Override public org.hibernate.dialect.temporaltype.spi.TemporalValueSemantics getTemporalValueSemantics() { return d().getTemporalValueSemantics(); }
    @Override public org.hibernate.dialect.temptable.spi.TemporaryTableExporter getTemporaryTableExporter() { return d().getTemporaryTableExporter(); }
    @Override public org.hibernate.dialect.type.spi.TimeZoneSupport getTimeZoneSupport() { return d().getTimeZoneSupport(); }
    @Override public org.hibernate.dialect.schema.spi.TruncateSupport getTruncateSupport() { return d().getTruncateSupport(); }
    @Override public org.hibernate.dialect.function.spi.TupleCountSupport getTupleCountSupport() { return d().getTupleCountSupport(); }
    @Override public org.hibernate.dialect.type.spi.TypeSizingProfile getTypeSizingProfile() { return d().getTypeSizingProfile(); }
    @Override public org.hibernate.dialect.unique.spi.UniqueDelegate getUniqueDelegate() { return d().getUniqueDelegate(); }
    @Override public org.hibernate.tool.schema.spi.Exporter<org.hibernate.mapping.UserDefinedType> getUserDefinedTypeExporter() { return d().getUserDefinedTypeExporter(); }
    @Override public org.hibernate.dialect.sql.ast.spi.ValuesListSupport getValuesListSupport() { return d().getValuesListSupport(); }
    @Override public org.hibernate.exception.spi.ViolatedConstraintNameExtractor getViolatedConstraintNameExtractor() { return d().getViolatedConstraintNameExtractor(); }
    @Override public org.hibernate.dialect.function.spi.WindowFunctionSupport getWindowFunctionSupport() { return d().getWindowFunctionSupport(); }
    @Override public void initializeFunctionRegistry(org.hibernate.boot.model.FunctionContributions a0) { d().initializeFunctionRegistry(a0); }
    @Override public boolean isJdbcLogWarningsEnabledByDefault() { return d().isJdbcLogWarningsEnabledByDefault(); }
    @Override public org.hibernate.dialect.schema.spi.IndexNameQualification nameQualification() { return d().nameQualification(); }
    @Override public char openQuote() { return d().openQuote(); }
    @Override public java.lang.String quote(java.lang.String a0) { return d().quote(a0); }
    @Override public java.lang.String quoteCollation(java.lang.String a0) { return d().quoteCollation(a0); }
    @Override public java.lang.String render(org.hibernate.dialect.constraint.spi.CheckConstraintRenderRequest a0) { return d().render(a0); }
    @Override public java.lang.String renderAddConstraint(org.hibernate.dialect.constraint.spi.ForeignKeyConstraintRequest a0) { return d().renderAddConstraint(a0); }
    @Override public java.util.List<java.lang.String> renderCommands(org.hibernate.dialect.schema.spi.TruncateRequest a0) { return d().renderCommands(a0); }
    @Override public java.lang.String renderDropConstraint(org.hibernate.dialect.constraint.spi.ForeignKeyDropRequest a0) { return d().renderDropConstraint(a0); }
    @Override public boolean requiresSelfReferentialForeignKeyNullification() { return d().requiresSelfReferentialForeignKeyNullification(); }
    @Override public boolean requiresViewColumnList() { return d().requiresViewColumnList(); }
    @Override public org.hibernate.type.descriptor.jdbc.JdbcType resolveSqlTypeDescriptor(java.lang.String a0, int a1, int a2, int a3, org.hibernate.type.descriptor.jdbc.spi.JdbcTypeRegistry a4) { return d().resolveSqlTypeDescriptor(a0, a1, a2, a3, a4); }
    @Override public int resolveSqlTypeLength(java.lang.String a0, int a1, int a2, int a3, int a4) { return d().resolveSqlTypeLength(a0, a1, a2, a3, a4); }
    @Override public boolean supports(org.hibernate.dialect.constraint.spi.CheckConstraintPlacement a0) { return d().supports(a0); }
    @Override public boolean supportsAlterTableConstraints() { return d().supportsAlterTableConstraints(); }
    @Override public boolean supportsCrossJoin() { return d().supportsCrossJoin(); }
    @Override public boolean supportsFilterClause() { return d().supportsFilterClause(); }
    @Override public boolean supportsNationalizedMethods() { return d().supportsNationalizedMethods(); }
    @Override public boolean supportsOnDeleteAction(org.hibernate.annotations.OnDeleteAction a0) { return d().supportsOnDeleteAction(a0); }
    @Override public boolean supportsOrdinalSelectItemReference() { return d().supportsOrdinalSelectItemReference(); }
    @Override public boolean supportsUserDefinedTypes() { return d().supportsUserDefinedTypes(); }
    @Override public java.lang.String tableCreationOptions() { return d().tableCreationOptions(); }
    @Override public boolean throttleDdl() { return d().throttleDdl(); }
    @Override public java.lang.String timestampaddPattern(org.hibernate.query.common.TemporalUnit a0, jakarta.persistence.TemporalType a1, org.hibernate.dialect.temporaltype.spi.IntervalType a2) { return d().timestampaddPattern(a0, a1, a2); }
    @Override public java.lang.String timestampdiffPattern(org.hibernate.query.common.TemporalUnit a0, jakarta.persistence.TemporalType a1, jakarta.persistence.TemporalType a2) { return d().timestampdiffPattern(a0, a1, a2); }
    @Override public java.lang.String toBooleanValueString(boolean a0) { return d().toBooleanValueString(a0); }
    @Override public java.lang.String toQuotedIdentifier(java.lang.String a0) { return d().toQuotedIdentifier(a0); }
    @Override public java.lang.String translateDurationField(org.hibernate.query.common.TemporalUnit a0) { return d().translateDurationField(a0); }
    @Override public java.lang.String translateExtractField(org.hibernate.query.common.TemporalUnit a0) { return d().translateExtractField(a0); }
    @Override public java.lang.String trimPattern(org.hibernate.query.sqm.TrimSpec a0, boolean a1) { return d().trimPattern(a0, a1); }
    @Override public org.hibernate.dialect.schema.spi.TruncateMode truncateMode() { return d().truncateMode(); }
    @Override protected org.hibernate.dialect.lock.spi.LockingClauseStrategy buildLockingClauseStrategy(org.hibernate.dialect.lock.spi.PessimisticLockKind a0, org.hibernate.dialect.lock.spi.RowLockStrategy a1, org.hibernate.LockOptions a2, java.util.Set<org.hibernate.spi.NavigablePath> a3) { return invoke("buildLockingClauseStrategy", new java.lang.Class<?>[]{org.hibernate.dialect.lock.spi.PessimisticLockKind.class, org.hibernate.dialect.lock.spi.RowLockStrategy.class, org.hibernate.LockOptions.class, java.util.Set.class}, a0, a1, a2, a3); }
    @Override protected java.lang.String castType(int a0) { return invoke("castType", new java.lang.Class<?>[]{int.class}, a0); }
    @Override protected java.lang.String columnType(int a0) { return invoke("columnType", new java.lang.Class<?>[]{int.class}, a0); }
    @Override protected void contributeDefaultProperties(java.util.Properties a0) { invoke("contributeDefaultProperties", new java.lang.Class<?>[]{java.util.Properties.class}, a0); }
    @Override protected void contributeKeywords(org.hibernate.dialect.identifier.spi.KeywordRegistration a0) { invoke("contributeKeywords", new java.lang.Class<?>[]{org.hibernate.dialect.identifier.spi.KeywordRegistration.class}, a0); }
    @Override protected org.hibernate.dialect.DatabaseVersion getMinimumSupportedVersion() { return invoke("getMinimumSupportedVersion", new java.lang.Class<?>[]{}); }
    @Override protected java.lang.String narrowCastType(int a0) { return invoke("narrowCastType", new java.lang.Class<?>[]{int.class}, a0); }
    @Override protected void registerColumnTypes(org.hibernate.boot.model.TypeContributions a0, org.hibernate.service.ServiceRegistry a1) { invoke("registerColumnTypes", new java.lang.Class<?>[]{org.hibernate.boot.model.TypeContributions.class, org.hibernate.service.ServiceRegistry.class}, a0, a1); }
    @Override protected java.lang.Integer resolveSqlTypeCode(java.lang.String a0, java.lang.String a1, org.hibernate.type.spi.TypeConfiguration a2) { return invoke("resolveSqlTypeCode", new java.lang.Class<?>[]{java.lang.String.class, java.lang.String.class, org.hibernate.type.spi.TypeConfiguration.class}, a0, a1, a2); }
    @Override protected java.lang.Integer resolveSqlTypeCode(java.lang.String a0, org.hibernate.type.spi.TypeConfiguration a1) { return invoke("resolveSqlTypeCode", new java.lang.Class<?>[]{java.lang.String.class, org.hibernate.type.spi.TypeConfiguration.class}, a0, a1); }
}

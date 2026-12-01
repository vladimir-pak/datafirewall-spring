package com.gpb.datafirewall.parser;

import com.gpb.datafirewall.parser.ast.*;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Генератор Java Source (код Java в String) на основе AST
 *
 * Важно: Janino НЕ поддерживает switch-expression, поэтому используем if/else.
 */
public class JavaRuleGenerator {
    public static final String GENERATOR_VERSION = "14-strict-conversions";
    private static final Pattern INTERVAL_PART = Pattern.compile(
            "\\G\\s*([+-]?\\d+)\\s+(years?|months?|weeks?|days?)\\b", Pattern.CASE_INSENSITIVE);

    /**
     * Семантика следующая
     * NOT UNKNOWN       → UNKNOWN
     * UNKNOWN AND FALSE → FALSE
     * UNKNOWN AND TRUE  → UNKNOWN
     * UNKNOWN OR TRUE   → TRUE
     * UNKNOWN OR FALSE  → UNKNOWN
     */

    /** Mutable generation state is local to one invocation; the generator is reusable. */
    private static final class GenerationContext extends LinkedHashSet<String> {
        private final StringBuilder statements = new StringBuilder();
        private final java.util.Deque<java.util.List<String>> operands = new java.util.ArrayDeque<>();
        private int nextId;
        private int indent = 3;

        private String next(String prefix) { return prefix + nextId++; }
        private void line(String text) {
            statements.append("  ".repeat(indent)).append(text).append('\n');
        }
        private void open(String text) { line(text + " {"); indent++; }
        private void close() { indent--; line("}"); }
    }

    /** Rule header: source included verbatim in every generated rule. */
    private static final String RULE_HEADER = """
            import java.util.*;
            import java.util.regex.*;
            import java.time.*;
            import java.time.format.*;
            import com.gpb.datafirewall.model.Rule;
            public class %s implements Rule {
            """;

    /** Value and conversion helpers: source included verbatim in every generated rule. */
    private static final String VALUE_AND_CONVERSION_HELPERS = """
              private String toStringSafe(Object o){ return o==null?null:o.toString(); }
              private boolean isSqlNull(Object value){
                return value==null || value==MISSING || (value instanceof String && ((String)value).isEmpty());
              }
              // MISSING differs from a present JSON null and from the string "NULL".
              private static final Object MISSING = new Object();
              private static final int UNKNOWN = -1;
              private static final int FALSE = 0;
              private static final int TRUE = 1;
              private Object getField(java.util.Map<String,String> data, String key){
                String value = (String)data.get(key);
                return value != null || data.containsKey(key) ? value : MISSING;
              }
              private IllegalArgumentException conversionError(String type, Object value, Throwable cause){
                String text=String.valueOf(value).replace('\\n',' ').replace('\\r',' ');
                if(text.length()>100) text=text.substring(0,100)+"...";
                return new IllegalArgumentException("Cannot convert value ["+text+"] to "+type,cause);
              }
              private boolean isEmptySqlValue(Object v){
                return v==null || v instanceof String && ((String)v).trim().isEmpty();
              }
              private Double toDoubleOrNull(Object v){
                if(isEmptySqlValue(v)) return null;
                try {
                  double d=Double.parseDouble(v.toString().trim());
                  if(!Double.isFinite(d)) throw new NumberFormatException("Non-finite number");
                  return Double.valueOf(d);
                } catch(NumberFormatException e){ throw conversionError("DOUBLE",v,e); }
              }
              private Double tryDoubleOrNull(Object v){
                try { return toDoubleOrNull(v); }
                catch(IllegalArgumentException ex){ return null; }
              }
              private Integer utf8Length(String s){
                return s==null ? null : Integer.valueOf(s.codePointCount(0, s.length()));
              }
              private Integer toIntOrNull(Object v){
                if(isEmptySqlValue(v)) return null;
                String s=v.toString().trim();
                if(s.endsWith(".0")) s=s.substring(0,s.length()-2);
                try { return Integer.valueOf(s); }
                catch(NumberFormatException ex){ throw conversionError("INTEGER",v,ex); }
              }
              private String castString(Object v){
                if(v==null) return null;
                if(v instanceof Double){
                  double d = ((Double)v).doubleValue();
                  if(d == Math.rint(d)) return String.valueOf((long)d);
                }
                if(v instanceof Float){
                  float f = ((Float)v).floatValue();
                  if(f == Math.rint(f)) return String.valueOf((long)f);
                }
                return v.toString();
              }
            """;

    /** String and regex helpers: source included verbatim in every generated rule. */
    private static final String STRING_AND_REGEX_HELPERS = """
              private String substringSql(Object src, Object startObj, Object lenObj){
                String s = toStringSafe(src);
                Integer start = toIntOrNull(startObj);
                Integer len = toIntOrNull(lenObj);
                if(s==null || start==null || len==null) return null;
                if(len <= 0) return "";
                int from;
                if(start > 0) from = start - 1;
                else if(start < 0) from = s.length() + start;
                else from = 0;
                if(from < 0 || from >= s.length()) return "";
                int to = (int)Math.min((long)from + len, (long)s.length());
                return s.substring(from, to);
              }
              private boolean regexp_like(Object v, Object p){
                String s = toStringSafe(v);
                String pat = toStringSafe(p);
                if(s==null || pat==null) return false;
                return Pattern.compile(pat).matcher(s).find();
              }
              private Object regexpSql(Object v, Object p){
                String value = toStringSafe(v);
                String pattern = toStringSafe(p);
                if(value == null || pattern == null) return MISSING;
                return Boolean.valueOf(Pattern.compile(pattern).matcher(value).find());
              }
            """;

    /** Date helpers: source included verbatim in every generated rule. */
    private static final String DATE_HELPERS = """
              private LocalDate toDateOrNull(Object v){
                if(isEmptySqlValue(v)) return null;
                if(v instanceof LocalDate) return (LocalDate)v;
                if(v instanceof LocalDateTime) return ((LocalDateTime)v).toLocalDate();
                if(v instanceof OffsetDateTime) return ((OffsetDateTime)v).toLocalDate();
                if(v instanceof ZonedDateTime) return ((ZonedDateTime)v).toLocalDate();
                String text=v.toString().trim().replace(' ','T');
                try { return LocalDate.parse(text); } catch(DateTimeParseException ex) {}
                try { return LocalDateTime.parse(text).toLocalDate(); } catch(DateTimeParseException ex) {}
                try { return OffsetDateTime.parse(text).toLocalDate(); } catch(DateTimeParseException ex) {}
                throw conversionError("DATE",v,null);
              }
              private LocalDate tryDateOrNull(Object v){
                try { return toDateOrNull(v); }
                catch(IllegalArgumentException ex){ return null; }
              }
              private LocalDate current_date(){ return LocalDate.now(ZoneId.systemDefault()); }
              private LocalDate now(){ return LocalDate.now(ZoneId.systemDefault()); }
              private LocalDate years_add(Object date, Object years){
                LocalDate d = toDateOrNull(date);
                Double y = toDoubleOrNull(years);
                if(d==null || y==null) return null;
                return d.plusYears(y.longValue());
              }
            """;

    /** Date expression helpers: source included verbatim in every generated rule. */
    private static final String DATE_EXPRESSION_HELPERS = """
              private Period ageSql(Object endValue, Object startValue){
                LocalDate end = toDateOrNull(endValue);
                LocalDate start = toDateOrNull(startValue);
                if(end==null || start==null) return null;
                int sign = end.isBefore(start) ? -1 : 1;
                LocalDate earlier = sign < 0 ? end : start;
                LocalDate later = sign < 0 ? start : end;
                int years = later.getYear() - earlier.getYear();
                int months = later.getMonthValue() - earlier.getMonthValue();
                int days = later.getDayOfMonth() - earlier.getDayOfMonth();
                // PostgreSQL AGE borrows days from the earlier date's month.
                if(days < 0){ days += earlier.lengthOfMonth(); months--; }
                if(months < 0){ months += 12; years--; }
                return Period.of(sign * years, sign * months, sign * days);
              }
              private Number extractSql(String unit, Object value){
                if(value==null) return null;
                if(value instanceof Period){
                  Period p = (Period)value;
                  long months = p.toTotalMonths();
                  if("year".equals(unit)) return Long.valueOf(months / 12);
                  if("month".equals(unit)) return Long.valueOf(months % 12);
                  if("day".equals(unit)) return Long.valueOf(p.getDays());
                  throw new IllegalArgumentException("Unsupported EXTRACT unit for interval: " + unit);
                }
                if(isTimestampObject(value)){
                  LocalDateTime t = toTimestampOrNull(value);
                  if("hour".equals(unit)) return Long.valueOf(t.getHour());
                  if("minute".equals(unit)) return Long.valueOf(t.getMinute());
                  if("second".equals(unit)) return Double.valueOf(t.getSecond()+t.getNano()/1000000000d);
                  if("milliseconds".equals(unit)) return Double.valueOf(t.getSecond()*1000d+t.getNano()/1000000d);
                  if("microseconds".equals(unit)) return Double.valueOf(t.getSecond()*1000000d+t.getNano()/1000d);
                  if("epoch".equals(unit)) {
                    if(value instanceof LocalDateTime) return Double.valueOf(t.toEpochSecond(ZoneOffset.UTC)+t.getNano()/1000000000d);
                    Instant instant=timestampInstant(value);
                    return Double.valueOf(instant.getEpochSecond()+instant.getNano()/1000000000d);
                  }
                }
                LocalDate d = toDateOrNull(value);
                if(d==null) return null;
                if("epoch".equals(unit)) return Long.valueOf(d.toEpochDay()*86400L);
                if("year".equals(unit)) return Long.valueOf(d.getYear());
                if("month".equals(unit)) return Long.valueOf(d.getMonthValue());
                if("day".equals(unit)) return Long.valueOf(d.getDayOfMonth());
                if("quarter".equals(unit)) return Long.valueOf((d.getMonthValue() - 1) / 3 + 1);
                if("dow".equals(unit)) return Long.valueOf(d.getDayOfWeek().getValue() % 7);
                if("isodow".equals(unit)) return Long.valueOf(d.getDayOfWeek().getValue());
                if("doy".equals(unit)) return Long.valueOf(d.getDayOfYear());
                if("week".equals(unit)) return Long.valueOf(d.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR));
                if("isoyear".equals(unit)) return Long.valueOf(d.get(java.time.temporal.IsoFields.WEEK_BASED_YEAR));
                throw new IllegalArgumentException("Unsupported EXTRACT unit for date: " + unit);
              }
              private boolean compareIntervalSql(Object left, String op, Object right){
                if(left==null || right==null) return false;
                Period a = (Period)left;
                Period b = (Period)right;
                // PostgreSQL interval comparisons treat a month as 30 days.
                int cmp = Long.compare(intervalDays(a), intervalDays(b));
                if("=".equals(op)) return cmp==0;
                if("!=".equals(op) || "<>".equals(op)) return cmp!=0;
                if(">".equals(op)) return cmp>0;
                if("<".equals(op)) return cmp<0;
                if(">=".equals(op)) return cmp>=0;
                if("<=".equals(op)) return cmp<=0;
                throw new IllegalArgumentException("Unsupported interval comparison: " + op);
              }
            """;

    /** Sql function helpers: source included verbatim in every generated rule. */
    private static final String SQL_FUNCTION_HELPERS = """
              private boolean decodeMatch(Object value, Object search, int mode){
                if(value==null || search==null) return value==search;
                if(mode==1){
                  java.math.BigDecimal left, right;
                  try { left=new java.math.BigDecimal(value.toString().trim()); }
                  catch(NumberFormatException ex){ throw conversionError("NUMERIC",value,ex); }
                  try { right=new java.math.BigDecimal(search.toString().trim()); }
                  catch(NumberFormatException ex){ throw conversionError("NUMERIC",search,ex); }
                  return left.compareTo(right)==0;
                }
                if(mode==2) return dateEq(value,search);
                if(mode==3) return timestampCompare(value,"=",search);
                if(mode==4) return sqlEquals(value,search);
                return java.util.Objects.equals(toStringSafe(value),toStringSafe(search));
              }
              private Period negateInterval(Object value){
                return value==null ? null : ((Period)value).negated();
              }
              private long intervalDays(Period value){
                return value.toTotalMonths() * 30L + value.getDays();
              }
              private LocalDateTime toTimestampOrNull(Object value){
                if(value==null) return null;
                if(value instanceof LocalDateTime) return (LocalDateTime)value;
                if(value instanceof LocalDate) return ((LocalDate)value).atStartOfDay();
                if(value instanceof Instant) return LocalDateTime.ofInstant((Instant)value, ZoneId.systemDefault());
                if(value instanceof OffsetDateTime) return LocalDateTime.ofInstant(((OffsetDateTime)value).toInstant(),ZoneId.systemDefault());
                if(value instanceof ZonedDateTime) return LocalDateTime.ofInstant(((ZonedDateTime)value).toInstant(),ZoneId.systemDefault());
                String s=value.toString().trim().replace(' ', 'T');
                try { return LocalDateTime.parse(s); } catch(DateTimeException ex) {}
                try { return LocalDateTime.ofInstant(OffsetDateTime.parse(s).toInstant(),ZoneId.systemDefault()); } catch(DateTimeException ex) {}
                try { return LocalDate.parse(s).atStartOfDay(); }
                catch(DateTimeException ex) { throw conversionError("TIMESTAMP",value,ex); }
              }
              private ZonedDateTime timestampSql(Object value, String pattern){
                if(value==null) return null;
                if(pattern==null){
                  Double seconds=tryDoubleOrNull(value);
                  if(seconds==null){
                    if(isTimestampObject(value)){ Instant instant=timestampInstant(value); return instant==null?null:instant.atZone(ZoneId.systemDefault()); }
                    try { return OffsetDateTime.parse(value.toString().trim().replace(' ', 'T')).toInstant().atZone(ZoneId.systemDefault()); } catch(DateTimeException ex) {}
                    LocalDateTime t=toTimestampOrNull(value); return t==null?null:t.atZone(ZoneId.systemDefault());
                  }
                  if(!Double.isFinite(seconds.doubleValue())) throw conversionError("EPOCH TIMESTAMP",value,null);
                  long whole=(long)Math.floor(seconds.doubleValue());
                  long nanos=Math.round((seconds.doubleValue()-whole)*1000000000d);
                  try { return Instant.ofEpochSecond(whole,nanos).atZone(ZoneId.systemDefault()); }
                  catch(DateTimeException ex){ throw conversionError("EPOCH TIMESTAMP",value,ex); }
                }
                try {
                  DateTimeFormatterBuilder builder=new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern)
                    .parseDefaulting(java.time.temporal.ChronoField.YEAR,1970)
                    .parseDefaulting(java.time.temporal.ChronoField.MONTH_OF_YEAR,1)
                    .parseDefaulting(java.time.temporal.ChronoField.DAY_OF_MONTH,1)
                    .parseDefaulting(java.time.temporal.ChronoField.MINUTE_OF_HOUR,0)
                    .parseDefaulting(java.time.temporal.ChronoField.SECOND_OF_MINUTE,0);
                  if(pattern.indexOf('h')<0) builder.parseDefaulting(java.time.temporal.ChronoField.HOUR_OF_DAY,0);
                  DateTimeFormatter formatter=builder.toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);
                  java.time.temporal.TemporalAccessor parsed=formatter.parse(value.toString().trim());
                  if(parsed.isSupported(java.time.temporal.ChronoField.OFFSET_SECONDS)){
                    return OffsetDateTime.from(parsed).toInstant().atZone(ZoneId.systemDefault());
                  }
                  return LocalDateTime.from(parsed).atZone(ZoneId.systemDefault());
                } catch(DateTimeException ex){ throw conversionError("TIMESTAMP",value,ex); }
              }
              private boolean timestampCompare(Object a, String op, Object b){
                LocalDateTime left=toTimestampOrNull(a), right=toTimestampOrNull(b);
                if(left==null || right==null) return false;
                int cmp;
                if(a instanceof ZonedDateTime || a instanceof OffsetDateTime || a instanceof Instant
                    || b instanceof ZonedDateTime || b instanceof OffsetDateTime || b instanceof Instant){
                  cmp=timestampInstant(a).compareTo(timestampInstant(b));
                } else cmp=left.compareTo(right);
                if("=".equals(op)) return cmp==0;
                if("!=".equals(op)||"<>".equals(op)) return cmp!=0;
                if(">".equals(op)) return cmp>0;
                if("<".equals(op)) return cmp<0;
                if(">=".equals(op)) return cmp>=0;
                if("<=".equals(op)) return cmp<=0;
                throw new IllegalArgumentException("Unsupported timestamp comparison: "+op);
              }
              private boolean isTimestampObject(Object value){
                return value instanceof LocalDateTime || value instanceof ZonedDateTime || value instanceof OffsetDateTime || value instanceof Instant;
              }
              private Instant timestampInstant(Object value){
                if(value instanceof Instant) return (Instant)value;
                if(value instanceof ZonedDateTime) return ((ZonedDateTime)value).toInstant();
                if(value instanceof OffsetDateTime) return ((OffsetDateTime)value).toInstant();
                LocalDateTime t=toTimestampOrNull(value);
                return t==null?null:t.atZone(ZoneId.systemDefault()).toInstant();
              }
              private boolean sqlEquals(Object left, Object right){
                if(left instanceof Period || right instanceof Period){
                  return left instanceof Period && right instanceof Period
                    && intervalDays((Period)left)==intervalDays((Period)right);
                }
                if(isTimestampObject(left) || isTimestampObject(right)){
                  return timestampCompare(left,"=",right);
                }
                if(left instanceof LocalDate || right instanceof LocalDate){
                  return dateEq(left,right);
                }
                return java.util.Objects.equals(left,right);
              }
              private String utf8Substring(Object src, Object startObj, Object lenObj){
                String s=toStringSafe(src);
                Integer start=toIntOrNull(startObj), len=toIntOrNull(lenObj);
                if(s==null || start==null || len==null) return null;
                if(len.intValue()<=0) return "";
                int count=s.codePointCount(0,s.length());
                long from=start.intValue()>0 ? (long)start.intValue()-1 : start.intValue()<0 ? (long)count+start.intValue() : 0;
                if(from<0 || from>=count) return "";
                int to=(int)Math.min(from+len.intValue(),(long)count);
                return s.substring(s.offsetByCodePoints(0,(int)from),s.offsetByCodePoints(0,to));
              }
              private String btrimSql(Object value, Object characters){
                String s=toStringSafe(value), chars=toStringSafe(characters);
                if(s==null || chars==null) return null;
                int from=0, to=s.length();
                while(from<to){
                  int cp=s.codePointAt(from);
                  if(chars.indexOf(cp)<0) break;
                  from+=Character.charCount(cp);
                }
                while(to>from){
                  int cp=s.codePointBefore(to);
                  if(chars.indexOf(cp)<0) break;
                  to-=Character.charCount(cp);
                }
                return s.substring(from,to);
              }
              private Double absSql(Object value){
                Double n=toDoubleOrNull(value);
                return n==null ? null : Double.valueOf(Math.abs(n.doubleValue()));
              }
              private String postgresRegex(String pattern){
                String[] classes={"alnum","alpha","ascii","blank","cntrl","digit","graph","lower","print","punct","space","upper","xdigit"};
                String[] names={"Alnum","Alpha","ASCII","Blank","Cntrl","Digit","Graph","Lower","Print","Punct","Space","Upper","XDigit"};
                String out=pattern;
                for(int i=0;i<classes.length;i++) out=out.replace("[:"+classes[i]+":]","\\\\p{"+names[i]+"}");
                out=out.replace("\\\\m","(?<!\\\\w)(?=\\\\w)").replace("\\\\M","(?<=\\\\w)(?!\\\\w)");
                return out.replace("\\\\y","\\\\b").replace("\\\\Y","\\\\B");
              }
              private String regexReplacement(java.util.regex.Matcher match, String replacement){
                StringBuilder out=new StringBuilder();
                for(int i=0;i<replacement.length();i++){
                  char c=replacement.charAt(i);
                  if(c=='\\\\' && i+1<replacement.length()){
                    char next=replacement.charAt(++i);
                    if(next>='1' && next<='9'){
                      int group=next-'0';
                      String value=group<=match.groupCount() ? match.group(group) : null;
                      if(value!=null) out.append(value);
                    } else if(next=='&') out.append(match.group());
                    else if(next=='\\\\') out.append('\\\\');
                    else out.append('\\\\').append(next);
                  } else out.append(c);
                }
                return out.toString();
              }
              private String regexpReplaceSql(Object value, Object patternValue, Object replacementValue, Object flagsValue){
                String s=toStringSafe(value), regex=toStringSafe(patternValue), replacement=toStringSafe(replacementValue), flags=toStringSafe(flagsValue);
                if(s==null || regex==null || replacement==null || flags==null) return null;
                int options=Pattern.UNICODE_CHARACTER_CLASS|Pattern.DOTALL;
                boolean global=false, quoted=false;
                for(int i=0;i<flags.length();i++){
                  char flag=flags.charAt(i);
                  if(flag=='g') global=true;
                  else if(flag=='i') options|=Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE;
                  else if(flag=='c') options&=~Pattern.CASE_INSENSITIVE;
                  else if(flag=='s') { options|=Pattern.DOTALL; options&=~Pattern.MULTILINE; }
                  else if(flag=='n'||flag=='m') { options&=~Pattern.DOTALL; options|=Pattern.MULTILINE; }
                  else if(flag=='p') { options&=~Pattern.DOTALL; options&=~Pattern.MULTILINE; }
                  else if(flag=='w') options|=Pattern.DOTALL|Pattern.MULTILINE;
                  else if(flag=='x') options|=Pattern.COMMENTS;
                  else if(flag=='t') options&=~Pattern.COMMENTS;
                  else if(flag=='q') quoted=true;
                  else throw new IllegalArgumentException("Unsupported REGEXP_REPLACE flag: "+flag);
                }
                if(quoted) options&=~Pattern.COMMENTS;
                java.util.regex.Matcher matcher=Pattern.compile(quoted ? Pattern.quote(regex) : postgresRegex(regex),options).matcher(s);
                StringBuilder out=new StringBuilder();
                int end=0;
                while(matcher.find()){
                  out.append(s.substring(end,matcher.start())).append(regexReplacement(matcher,replacement));
                  end=matcher.end();
                  if(!global) break;
                }
                return out.append(s.substring(end)).toString();
              }
            """;

    /** Comparison helpers: source included verbatim in every generated rule. */
    private static final String COMPARISON_HELPERS = """
              private String replace(Object src, Object target, Object replacement){
                String s = toStringSafe(src);
                String t = toStringSafe(target);
                String r = toStringSafe(replacement);
                if(s==null || t==null || r==null) return s;
                return s.replace(t, r);
              }
              private String utf8_lower(Object v){
                String s = toStringSafe(v);
                return s==null ? null : s.toLowerCase(Locale.ROOT);
              }
              private String trim(Object v){
                String s = toStringSafe(v);
                return s==null ? null : s.trim();
              }
              private String concat(Object... args){
                StringBuilder sb = new StringBuilder();
                if(args!=null){
                  for(Object a : args){
                    String s = toStringSafe(a);
                    if(s!=null) sb.append(s);
                  }
                }
                return sb.toString();
              }
              private boolean numEq(Object a, Object b){ Double da=toDoubleOrNull(a), db=toDoubleOrNull(b); return da!=null && db!=null && Double.compare(da,db)==0; }
              private boolean numEqBoolean(Object value, boolean expected){
                if(value==null) return false;
                if(value instanceof String){
                  String s=(String)value;
                  if(s.length()==1 && (s.charAt(0)=='1'||s.charAt(0)=='0')) return s.charAt(0)==(expected?'1':'0');
                  if("true".equalsIgnoreCase(s)) return expected;
                  if("false".equalsIgnoreCase(s)) return !expected;
                } else if(value instanceof Boolean){
                  return ((Boolean)value).booleanValue()==expected;
                }
                Double number=toDoubleOrNull(value);
                return number!=null && Double.compare(number.doubleValue(),expected?1d:0d)==0;
              }
              private boolean numNe(Object a, Object b){ Double da=toDoubleOrNull(a), db=toDoubleOrNull(b); return da!=null && db!=null && Double.compare(da,db)!=0; }
              private boolean numGt(Object a, Object b){ Double da=toDoubleOrNull(a), db=toDoubleOrNull(b); return da!=null && db!=null && da>db; }
              private boolean numLt(Object a, Object b){ Double da=toDoubleOrNull(a), db=toDoubleOrNull(b); return da!=null && db!=null && da<db; }
              private boolean numGe(Object a, Object b){ Double da=toDoubleOrNull(a), db=toDoubleOrNull(b); return da!=null && db!=null && da>=db; }
              private boolean numLe(Object a, Object b){ Double da=toDoubleOrNull(a), db=toDoubleOrNull(b); return da!=null && db!=null && da<=db; }
              private boolean dateEq(Object a, Object b){ LocalDate da=toDateOrNull(a), db=toDateOrNull(b); return da!=null && db!=null && da.isEqual(db); }
              private boolean dateNe(Object a, Object b){ LocalDate da=toDateOrNull(a), db=toDateOrNull(b); return da!=null && db!=null && !da.isEqual(db); }
              private boolean dateGt(Object a, Object b){ LocalDate da=toDateOrNull(a), db=toDateOrNull(b); return da!=null && db!=null && da.isAfter(db); }
              private boolean dateLt(Object a, Object b){ LocalDate da=toDateOrNull(a), db=toDateOrNull(b); return da!=null && db!=null && da.isBefore(db); }
              private boolean dateGe(Object a, Object b){ LocalDate da=toDateOrNull(a), db=toDateOrNull(b); return da!=null && db!=null && (da.isAfter(db)||da.isEqual(db)); }
              private boolean dateLe(Object a, Object b){ LocalDate da=toDateOrNull(a), db=toDateOrNull(b); return da!=null && db!=null && (da.isBefore(db)||da.isEqual(db)); }
              private Object add(Object a, Object b){
                if(a instanceof Period && b instanceof Period) return ((Period)a).plus((Period)b);
                if(b instanceof Period){ if(a instanceof LocalDateTime) return ((LocalDateTime)a).plus((Period)b); if(a instanceof ZonedDateTime) return ((ZonedDateTime)a).plus((Period)b); LocalDate d=toDateOrNull(a); return d==null?null:d.plus((Period)b); }
                if(a instanceof Period){ if(b instanceof LocalDateTime) return ((LocalDateTime)b).plus((Period)a); if(b instanceof ZonedDateTime) return ((ZonedDateTime)b).plus((Period)a); LocalDate d=toDateOrNull(b); return d==null?null:d.plus((Period)a); }
                Double da=toDoubleOrNull(a), db=toDoubleOrNull(b);
                if(da!=null && db!=null) return da+db;
                return null;
              }
              private Object sub(Object a, Object b){
                if(a instanceof Period && b instanceof Period) return ((Period)a).minus((Period)b);
                if(b instanceof Period){ if(a instanceof LocalDateTime) return ((LocalDateTime)a).minus((Period)b); if(a instanceof ZonedDateTime) return ((ZonedDateTime)a).minus((Period)b); LocalDate d=toDateOrNull(a); return d==null?null:d.minus((Period)b); }
                Double da=toDoubleOrNull(a), db=toDoubleOrNull(b);
                if(da!=null && db!=null) return da-db;
                return null;
              }
              private boolean isIntegralObject(Object v){
                if(v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) return true;
                if(v instanceof String) return ((String)v).matches("-?\\\\d+");
                return false;
              }
              private Object mul(Object a, Object b){ Double da=toDoubleOrNull(a), db=toDoubleOrNull(b); if(da!=null && db!=null) return da*db; return null; }
              private Object div(Object a, Object b){ Double da=toDoubleOrNull(a), db=toDoubleOrNull(b); if(da==null || db==null) return null; if(db==0d) throw new ArithmeticException("Division by zero"); return da/db; }
              private Object mod(Object a, Object b){
                if(isIntegralObject(a) && isIntegralObject(b)){
                  Long la = toLongOrNull(a);
                  Long lb = toLongOrNull(b);
                  if(la!=null && lb!=null){ if(lb==0L) throw new ArithmeticException("Modulo by zero"); return la % lb; }
                }
                Double da=toDoubleOrNull(a), db=toDoubleOrNull(b);
                if(da!=null && db!=null){ if(db==0d) throw new ArithmeticException("Modulo by zero"); return da%db; }
                return null;
              }
              private String sqlLikeToRegex(String pattern){
                if(pattern==null) return null;
                StringBuilder out = new StringBuilder();
                out.append("^");
                for(int i=0;i<pattern.length();i++){
                  char c = pattern.charAt(i);
                  if(c=='%'){
                    out.append(".*");
                  } else if(c=='_'){
                    out.append(".");
                  } else {
                    if("\\\\.[]{}()+-^$?|*".indexOf(c) >= 0){
                      out.append("\\\\\\\\");
                    }
                    out.append(c);
                  }
                }
                out.append("$");
                return out.toString();
              }
              private boolean likeSql(Object value, String pattern){
                String s = toStringSafe(value);
                if(s==null || pattern==null) return false;
                try{
                  return Pattern.compile(sqlLikeToRegex(pattern), Pattern.DOTALL).matcher(s).matches();
                } catch(PatternSyntaxException e){ throw conversionError("LIKE PATTERN",pattern,e); }
              }
              private boolean notLikeSql(Object value, String pattern){
                String s = toStringSafe(value);
                if(s==null || pattern==null) return false;
                try{
                  return !Pattern.compile(sqlLikeToRegex(pattern), Pattern.DOTALL).matcher(s).matches();
                } catch(PatternSyntaxException e){ throw conversionError("LIKE PATTERN",pattern,e); }
              }
              private boolean inSql(Object value, Object... options){
                if(value==null || options==null) return false;
                for(Object option : options){
                  if(option!=null && sqlEquals(value, option)) return true;
                }
                return false;
              }
              private boolean notInSql(Object value, Object... options){
                if(value==null || options==null) return false;
                boolean hasNullOption = false;
                for(Object option : options){
                  if(option==null){
                    hasNullOption = true;
                    continue;
                  }
                  if(sqlEquals(value, option)) return false;
                }
                if(hasNullOption) return false;
                return true;
              }
            """;

    /** Between and text helpers: source included verbatim in every generated rule. */
    private static final String BETWEEN_AND_TEXT_HELPERS = """
              private boolean betweenDateSql(Object value, Object from, Object to){
                LocalDate v=toDateOrNull(value), f=toDateOrNull(from), t=toDateOrNull(to);
                return v!=null && f!=null && t!=null && !v.isBefore(f) && !v.isAfter(t);
              }
              private boolean betweenNumericSql(Object value, Object from, Object to){
                Double v=toDoubleOrNull(value), f=toDoubleOrNull(from), t=toDoubleOrNull(to);
                return v!=null && f!=null && t!=null && v>=f && v<=t;
              }
              private boolean notBetweenDateSql(Object value, Object from, Object to){
                return value!=null && from!=null && to!=null && !betweenDateSql(value,from,to);
              }
              private boolean notBetweenNumericSql(Object value, Object from, Object to){
                return value!=null && from!=null && to!=null && !betweenNumericSql(value,from,to);
              }
              private boolean betweenSql(Object value, Object from, Object to){
                if(value==null || from==null || to==null) return false;
                if(value instanceof Period || from instanceof Period || to instanceof Period){
                  if(!(value instanceof Period) || !(from instanceof Period) || !(to instanceof Period)) return false;
                  long v=intervalDays((Period)value); return v>=intervalDays((Period)from) && v<=intervalDays((Period)to);
                }
                if(isTimestampObject(value) || isTimestampObject(from) || isTimestampObject(to)){
                  return timestampCompare(value,">=",from) && timestampCompare(value,"<=",to);
                }
                if(value instanceof Number || from instanceof Number || to instanceof Number){
                  Double a=toDoubleOrNull(value), b=toDoubleOrNull(from), c=toDoubleOrNull(to);
                  return a!=null && b!=null && c!=null && a>=b && a<=c;
                }
                if(value instanceof LocalDate || from instanceof LocalDate || to instanceof LocalDate){
                  LocalDate a=toDateOrNull(value), b=toDateOrNull(from), c=toDateOrNull(to);
                  return a!=null && b!=null && c!=null && !a.isBefore(b) && !a.isAfter(c);
                }
                Double v = tryDoubleOrNull(value);
                Double f = tryDoubleOrNull(from);
                Double t = tryDoubleOrNull(to);
                if(v!=null && f!=null && t!=null){
                  return v >= f && v <= t;
                }
                LocalDate dv = tryDateOrNull(value);
                LocalDate df = tryDateOrNull(from);
                LocalDate dt = tryDateOrNull(to);
                if(dv!=null && df!=null && dt!=null){
                  return !dv.isBefore(df) && !dv.isAfter(dt);
                }
                String sv = toStringSafe(value);
                String sf = toStringSafe(from);
                String st = toStringSafe(to);
                if(sv==null || sf==null || st==null) return false;
                return sv.compareTo(sf) >= 0 && sv.compareTo(st) <= 0;
              }
              private boolean notBetweenSql(Object value, Object from, Object to){
                if(value==null || from==null || to==null) return false;
                return !betweenSql(value, from, to);
              }
              private Long toLongOrNull(Object v){
                if(isEmptySqlValue(v)) return null;
                String s=v.toString().trim();
                if(s.endsWith(".0")) s=s.substring(0,s.length()-2);
                try { return Long.valueOf(s); }
                catch(NumberFormatException ex){ throw conversionError("BIGINT",v,ex); }
              }
            """;

    /**
     * Build the self-contained Java source for Janino from readable, independent blocks.
     * The runtime helpers are inlined so compiled rules have no extra runtime dependency.
     * The order and content of generated source are unchanged from v14.
     */
    public String generate(String className, Expr expr) {
        GenerationContext context = new GenerationContext();
        String condition = genBool(expr, context);

        return RULE_HEADER.formatted(className)
                + VALUE_AND_CONVERSION_HELPERS
                + STRING_AND_REGEX_HELPERS
                + DATE_HELPERS
                + DATE_EXPRESSION_HELPERS
                + SQL_FUNCTION_HELPERS
                + COMPARISON_HELPERS
                + BETWEEN_AND_TEXT_HELPERS
                + renderReferencedFields(context)
                + renderApply(context.statements.toString(), condition);
    }

    private String renderReferencedFields(Set<String> referencedFields) {
        String fieldsDeclaration;
        if (referencedFields.isEmpty()) {
            fieldsDeclaration = "  private static final Set<String> REFERENCED_FIELDS = Set.of();\n";
        } else {
            String fields = referencedFields.stream()
                    .map(field -> "      \"" + escapeJava(field) + "\"")
                    .collect(java.util.stream.Collectors.joining(",\n"));
            fieldsDeclaration = "  private static final Set<String> REFERENCED_FIELDS = Set.of(\n"
                    + fields + "\n  );\n";
        }
        return fieldsDeclaration + REFERENCED_FIELDS_METHOD;
    }

    private String renderApply(String statements, String condition) {
        return RULE_APPLY_TEMPLATE.formatted(statements, condition);
    }

    private static final String REFERENCED_FIELDS_METHOD = """
              @Override
              public Set<String> referencedFields() {
                return REFERENCED_FIELDS;
              }
            """;

    private static final String RULE_APPLY_TEMPLATE = """
              public boolean apply(java.util.Map<String,String> data){
                if(data==null) return false;
            %s    return %s == TRUE;
              }
            }
            """;

    private String functionName(FuncExpr f) {
        String name = f.funcName.toLowerCase(Locale.ROOT);
        if (name.startsWith("pg_catalog.")) return name.substring("pg_catalog.".length());
        if (name.startsWith("syslib.utf8_")) return name.substring("syslib.".length());
        return name;
    }

    private boolean isTimestampExpr(Expr e) {
        if (e instanceof CaseExpr c) {
            return !isIntervalExpr(e) && caseResults(c).stream().anyMatch(this::isTimestampExpr);
        }
        if (e instanceof CastExpr c) {
            return "timestamp".equalsIgnoreCase(c.asType) || "datetime".equalsIgnoreCase(c.asType);
        }
        if (e instanceof FuncExpr f) {
            String name = functionName(f);
            return name.equals("to_timestamp")
                    || (name.equals("coalesce") && !isIntervalExpr(e) && f.args.stream().anyMatch(this::isTimestampExpr))
                    || (name.equals("decode") && decodeResults(f).stream().anyMatch(this::isTimestampExpr));
        }
        if (e instanceof AddExpr a) return !isIntervalExpr(e) && (isTimestampExpr(a.left) || isTimestampExpr(a.right));
        if (e instanceof SubExpr sub) return !isIntervalExpr(e) && isTimestampExpr(sub.left);
        return false;
    }

    private void validateRegexpFlags(String flags) {
        for (int i = 0; i < flags.length(); i++) {
            if ("gicsnmpwxtq".indexOf(flags.charAt(i)) < 0) {
                throw new IllegalStateException("Unsupported REGEXP_REPLACE flag: " + flags.charAt(i));
            }
        }
    }

    /** Supported PostgreSQL format tokens; never pass a SQL mask directly to Java. */
    private String timestampPattern(String mask) {
        String[] sql = {"HH24", "HH12", "MONTH", "YYYY", "MON", "HH", "MI", "SS", "MS", "US", "MM", "DD", "AM", "PM", "OF"};
        String[] patterns = {"HH", "hh", "MMMM", "uuuu", "MMM", "hh", "mm", "ss", "SSS", "SSSSSS", "MM", "dd", "a", "a", "xxx"};
        StringBuilder out = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        for (int i = 0; i < mask.length();) {
            if (mask.charAt(i) == '"') {
                int end = mask.indexOf('"', i + 1);
                if (end < 0) throw new IllegalStateException("Unclosed literal in timestamp format: " + mask);
                literal.append(mask, i + 1, end);
                i = end + 1;
                continue;
            }
            if (mask.regionMatches(true, i, "FX", 0, 2)) { i += 2; continue; }
            if (mask.regionMatches(true, i, "TZH:TZM", 0, 7)) { appendTimestampLiteral(out, literal); out.append("xxx"); i += 7; continue; }
            if (mask.regionMatches(true, i, "FF", 0, 2) && i + 2 < mask.length()
                    && mask.charAt(i + 2) >= '1' && mask.charAt(i + 2) <= '9') {
                appendTimestampLiteral(out, literal);
                out.append("S".repeat(mask.charAt(i + 2) - '0'));
                i += 3;
                continue;
            }
            boolean matched = false;
            for (int token = 0; token < sql.length; token++) {
                if (mask.regionMatches(true, i, sql[token], 0, sql[token].length())) {
                    appendTimestampLiteral(out, literal);
                    out.append(patterns[token]); i += sql[token].length(); matched = true; break;
                }
            }
            if (matched) continue;
            char c = mask.charAt(i++);
            if (Character.isLetter(c)) {
                throw new IllegalStateException("Unsupported timestamp format token in: " + mask);
            }
            literal.append(c);
        }
        appendTimestampLiteral(out, literal);
        String pattern = out.toString();
        try { java.time.format.DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH); }
        catch (IllegalArgumentException ex) { throw new IllegalStateException("Invalid timestamp format: " + mask, ex); }
        return pattern;
    }

    private void appendTimestampLiteral(StringBuilder out, StringBuilder literal) {
        if (literal.length() == 0) return;
        out.append('\'').append(literal.toString().replace("'", "''")).append('\'');
        literal.setLength(0);
    }

    private boolean isIntervalExpr(Expr e) {
        if (e instanceof IntervalExpr) return true;
        if (e instanceof CaseExpr c) return caseResults(c).stream().anyMatch(this::isIntervalExpr);
        if (e instanceof CastExpr c) return "interval".equalsIgnoreCase(c.asType);
        if (e instanceof FuncExpr f) {
            String fn = functionName(f);
            if (fn.equals("age")) return true;
            if (fn.equals("coalesce")) return f.args.stream().anyMatch(this::isIntervalExpr);
            if (fn.equals("decode")) return decodeResults(f).stream().anyMatch(this::isIntervalExpr);
        }
        if (e instanceof AddExpr a) return isIntervalExpr(a.left) && isIntervalExpr(a.right);
        if (e instanceof SubExpr s) return isIntervalExpr(s.left) && isIntervalExpr(s.right);
        if (e instanceof UnaryMinusExpr u) return isIntervalExpr(u.expr);
        return false;
    }

    /** Only THEN/ELSE expressions determine CASE's return type; WHEN is boolean. */
    private java.util.List<Expr> caseResults(CaseExpr c) {
        java.util.List<Expr> results = new java.util.ArrayList<>();
        for (CaseExpr.Branch branch : c.branches) results.add(branch.result);
        results.add(c.elseExpr);
        return results;
    }

    /** Only result/default expressions determine DECODE's return type. */
    private java.util.List<Expr> decodeResults(FuncExpr f) {
        requireDecodeArity(f);
        java.util.List<Expr> results = new java.util.ArrayList<>();
        for (int i = 2; i < f.args.size(); i += 2) results.add(f.args.get(i));
        if (f.args.size() % 2 == 0) results.add(f.args.get(f.args.size() - 1));
        return results;
    }

    private void requireDecodeArity(FuncExpr f) {
        if (f.args.size() == 2) {
            throw new IllegalStateException("Conditional DECODE requires at least 3 arguments: "
                    + "value, search, result [, search, result ...] [, default]. "
                    + "The PostgreSQL binary DECODE(text, format) overload is not supported.");
        }
        requireArity(f, 3, 1000);
    }

    private int decodeComparisonMode(FuncExpr f) {
        java.util.List<Expr> inputs = new java.util.ArrayList<>();
        inputs.add(f.args.get(0));
        for (int i = 1; i + 1 < f.args.size(); i += 2) inputs.add(f.args.get(i));
        if (inputs.stream().anyMatch(this::isIntervalExpr)) return 4;
        if (inputs.stream().anyMatch(this::isTimestampExpr)) return 3;
        if (inputs.stream().anyMatch(this::isDateLikeExpr)) return 2;
        if (inputs.stream().anyMatch(this::isNumericExpr)) return 1;
        return 0;
    }

    /** Only evaluated searches/results contribute to DECODE; missing is not SQL null. */
    private String genDecode(FuncExpr f, Set<String> requiredFields) {
        requireDecodeArity(f);
        GenerationContext c = (GenerationContext) requiredFields;
        int mode = decodeComparisonMode(f);
        String result = c.next("v");
        String label = c.next("decode");
        c.line("Object " + result + " = MISSING;");
        c.open(label + ":");
        String value = genExpr(f.args.get(0), c);
        c.line("if(" + value + " == MISSING) break " + label + ";");
        for (int i = 1; i + 1 < f.args.size(); i += 2) {
            String search = genExpr(f.args.get(i), c);
            c.line("if(" + search + " == MISSING) break " + label + ";");
            c.open("if(decodeMatch(" + value + "," + search + "," + mode + "))");
            String selected = genExpr(f.args.get(i + 1), c);
            c.line(result + " = " + selected + ";");
            c.line("break " + label + ";");
            c.close();
        }
        String fallback = f.args.size() % 2 == 0
                ? genExpr(f.args.get(f.args.size() - 1), c) : "null";
        c.line(result + " = " + fallback + ";");
        c.close();
        return result;
    }

    /** A missing evaluated argument propagates; a later unneeded argument is not read. */
    private String genCoalesce(FuncExpr f, Set<String> requiredFields) {
        requireArity(f, 1, 1000);
        GenerationContext c = (GenerationContext) requiredFields;
        String result = c.next("v");
        String label = c.next("coalesce");
        c.line("Object " + result + " = null;");
        c.open(label + ":");
        for (Expr argument : f.args) {
            String value = genExpr(argument, c);
            c.open("if(" + value + " != null)");
            c.line(result + " = " + value + ";");
            c.line("break " + label + ";");
            c.close();
        }
        c.close();
        return result;
    }

    private void requireArity(FuncExpr f, int min, int max) {
        int actual = f.args == null ? 0 : f.args.size();
        if (actual < min || actual > max) {
            throw new IllegalStateException("Function " + f.funcName + " expects "
                    + (min == max ? String.valueOf(min) : min + ".." + max)
                    + " argument(s), got " + actual);
        }
    }

    private String extractUnit(Expr expr) {
        if (expr instanceof StringExpr s) return s.value.trim().toLowerCase(Locale.ROOT);
        if (expr instanceof IdentExpr i) return i.name.trim().toLowerCase(Locale.ROOT);
        throw new IllegalStateException("EXTRACT/DATE_PART unit must be a constant");
    }

    private void validateExtractUnit(String unit, Expr source) {
        boolean interval = isIntervalExpr(source);
        if (unit.equals("year") || unit.equals("month") || unit.equals("day")) return;
        if (!interval && (unit.equals("quarter") || unit.equals("dow") || unit.equals("isodow")
                || unit.equals("doy") || unit.equals("week") || unit.equals("isoyear") || unit.equals("epoch"))) return;
        if (isTimestampExpr(source) && (unit.equals("hour") || unit.equals("minute") || unit.equals("second")
                || unit.equals("milliseconds") || unit.equals("microseconds"))) return;
        throw new IllegalStateException("Unsupported EXTRACT/DATE_PART unit for "
                + (interval ? "interval: " : "date/timestamp: ") + unit);
    }

    /** Validate literal intervals during generation instead of silently returning null at runtime. */
    private String genInterval(String literal) {
        String text = literal == null ? "" : literal.trim();
        Matcher matcher = INTERVAL_PART.matcher(text);
        java.time.Period period = java.time.Period.ZERO;
        int end = 0;
        try {
            while (matcher.find()) {
                int count = Integer.parseInt(matcher.group(1));
                String unit = matcher.group(2).toLowerCase(Locale.ROOT);
                if (unit.startsWith("year")) period = period.plusYears(count);
                else if (unit.startsWith("month")) period = period.plusMonths(count);
                else if (unit.startsWith("week")) period = period.plusDays(Math.multiplyExact(count, 7));
                else period = period.plusDays(count);
                end = matcher.end();
            }
        } catch (ArithmeticException | NumberFormatException ex) {
            throw new IllegalStateException("INTERVAL is out of range: " + literal, ex);
        }
        if (end == 0 || end != text.length()) {
            throw new IllegalStateException("Unsupported INTERVAL: " + literal
                    + ". Expected integer years, months, weeks or days.");
        }
        return "Period.of(" + period.getYears() + "," + period.getMonths() + "," + period.getDays() + ")";
    }

    /** Распознаётся один раз при генерации, включая литералы 1.0 и 0.0. */
    private Boolean booleanNumericLiteral(Expr expr) {
        if (!(expr instanceof NumberExpr number)) return null;
        java.math.BigDecimal value = new java.math.BigDecimal(number.value);
        if (value.compareTo(java.math.BigDecimal.ONE) == 0) return Boolean.TRUE;
        if (value.compareTo(java.math.BigDecimal.ZERO) == 0) return Boolean.FALSE;
        return null;
    }

    private boolean isNumericExpr(Expr e) {
        if (e instanceof NumberExpr) return true;
        if (e instanceof CaseExpr c) return caseResults(c).stream().anyMatch(this::isNumericExpr);

        if (e instanceof CastExpr c) {
            String type = c.asType == null ? "" : c.asType.toLowerCase(Locale.ROOT);
            return type.equals("int")
                    || type.equals("integer")
                    || type.equals("bigint")
                    || type.equals("long")
                    || type.equals("double")
                    || type.equals("float")
                    || type.equals("decimal")
                    || type.equals("numeric");
        }

        if (e instanceof FuncExpr f) {
            String fn = functionName(f);
            return fn.equals("syslib.utf8_length")
                    || fn.equals("utf8_length")
                    || fn.equals("length")
                    || fn.equals("extract")
                    || fn.equals("date_part")
                    || fn.equals("abs")
                    || (fn.equals("coalesce") && f.args.stream().anyMatch(this::isNumericExpr))
                    || (fn.equals("decode") && decodeResults(f).stream().anyMatch(this::isNumericExpr));
        }

        return (e instanceof AddExpr)
                || (e instanceof SubExpr)
                || (e instanceof MulExpr)
                || (e instanceof DivExpr)
                || (e instanceof ModExpr)
                || (e instanceof UnaryMinusExpr);
    }

    private boolean isDateLikeExpr(Expr e) {
        if (e instanceof CaseExpr c) {
            return !isIntervalExpr(e) && caseResults(c).stream().anyMatch(this::isDateLikeExpr);
        }
        if (e instanceof FuncExpr f) {
            String fn = functionName(f);
            if (fn.equals("current_date") || fn.equals("now") || fn.equals("years_add") || fn.equals("to_date")) return true;
            if (fn.equals("coalesce")) return !isIntervalExpr(e) && f.args.stream().anyMatch(this::isDateLikeExpr);
            if (fn.equals("decode")) return decodeResults(f).stream().anyMatch(this::isDateLikeExpr);
        }

        if (e instanceof CastExpr c) {
            String type = c.asType == null ? "" : c.asType.toLowerCase(Locale.ROOT);
            return type.equals("date")
                    || type.equals("timestamp")
                    || type.equals("datetime");
        }

        if (e instanceof FieldExpr fe) {
            // Infer date type only from the attribute name (last logical-name segment).
            // A document title such as "ходатайства" contains "дата" by coincidence.
            String logicalName = fe.name;
            int lastDot = logicalName.lastIndexOf('.');
            String attributeName = logicalName.substring(lastDot + 1)
                    .trim()
                    .toLowerCase(Locale.ROOT);
            return attributeName.equals("дата") || attributeName.startsWith("дата ");
        }

        if (e instanceof AddExpr a) {
            return !isIntervalExpr(e) && (isDateLikeExpr(a.left) || isDateLikeExpr(a.right)
                    || isIntervalExpr(a.left) || isIntervalExpr(a.right));
        }
        if (e instanceof SubExpr s) {
            return !isIntervalExpr(e) && (isDateLikeExpr(s.left) || isIntervalExpr(s.right));
        }

        return false;
    }

    /** Emit primitive three-valued booleans, preserving left-to-right short circuit. */
    private String genBool(Expr e, Set<String> requiredFields) {
        if (e == null) throw new IllegalStateException("Missing boolean expression");
        GenerationContext c = (GenerationContext) requiredFields;
        if (e instanceof AndExpr || e instanceof OrExpr) {
            boolean and = e instanceof AndExpr;
            Expr leftExpr = and ? ((AndExpr)e).left : ((OrExpr)e).left;
            Expr rightExpr = and ? ((AndExpr)e).right : ((OrExpr)e).right;
            String left = genBool(leftExpr, c);
            String result = c.next("t");
            String decisive = and ? "FALSE" : "TRUE";
            String identity = and ? "TRUE" : "FALSE";
            c.line("int " + result + " = " + left + ";");
            c.open("if(" + result + " != " + decisive + ")");
            String right = genBool(rightExpr, c);
            c.line(result + " = " + right + " == " + decisive + " ? " + decisive
                    + " : (" + result + " == UNKNOWN || " + right + " == UNKNOWN ? UNKNOWN : "
                    + identity + ");");
            c.close();
            return result;
        }
        if (e instanceof NotExpr ne) {
            String inner = genBool(ne.expr, c);
            String result = c.next("t");
            c.line("int " + result + " = " + inner
                    + " == UNKNOWN ? UNKNOWN : (" + inner + " == TRUE ? FALSE : TRUE);");
            return result;
        }
        if (!isPredicate(e)) {
            throw new IllegalStateException("Unsupported boolean expression: " + e.getClass().getSimpleName());
        }
        if (e instanceof FuncExpr f) {
            requireArity(f, 2, 2);
            validateRegex(f.args.get(1));
        } else if (e instanceof RegexpExpr re) {
            validateRegex(re.pattern);
        }
        String value = genExpr(e, c);
        String result = c.next("t");
        c.line("int " + result + " = " + value
                + " == MISSING ? UNKNOWN : (Boolean.TRUE.equals(" + value + ") ? TRUE : FALSE);");
        return result;
    }

    private boolean isPredicate(Expr e) {
        return e instanceof CompareExpr || e instanceof IsNullExpr || e instanceof IsNotNullExpr
                || e instanceof LikeExpr || e instanceof NotLikeExpr || e instanceof RegexpExpr
                || e instanceof InExpr || e instanceof NotInExpr || e instanceof BetweenExpr
                || e instanceof NotBetweenExpr
                || (e instanceof FuncExpr f && functionName(f).equals("regexp_like"));
    }

    /**
     * Each scalar is evaluated once. A strict operation never receives MISSING:
     * its guard propagates the singleton before conversions or boolean negation.
     * Conditional constructs generate their own scopes instead of eager operands.
     */
    private String genExpr(Expr e, Set<String> requiredFields) {
        GenerationContext c = (GenerationContext) requiredFields;
        java.util.List<String> inputs = new java.util.ArrayList<>();
        c.operands.push(inputs);
        String result;
        try {
            if (e instanceof CaseExpr caseExpr) {
                result = genCase(caseExpr, c);
            } else if (e instanceof FuncExpr f && functionName(f).equals("decode")) {
                result = genDecode(f, c);
            } else if (e instanceof FuncExpr f && functionName(f).equals("coalesce")) {
                result = genCoalesce(f, c);
            } else if (e instanceof IsNullExpr || e instanceof IsNotNullExpr) {
                // IS [NOT] NULL handles MISSING as SQL null. Do not propagate
                // MISSING through the generic strict-operand guard here.
                String raw = genExprRaw(e, c);
                result = c.next("v");
                c.line("Object " + result + " = (Object)(" + raw + ");");
            } else if (e instanceof AndExpr || e instanceof OrExpr || e instanceof NotExpr) {
                String truth = genBool(e, c);
                result = c.next("v");
                c.line("Object " + result + " = " + truth
                        + " == UNKNOWN ? MISSING : (" + truth + " == TRUE ? Boolean.TRUE : Boolean.FALSE);");
            } else {
                String raw = genExprRaw(e, c);
                result = c.next("v");
                String guard = inputs.stream().map(v -> v + " == MISSING")
                        .collect(java.util.stream.Collectors.joining(" || "));
                c.line("Object " + result + " = "
                        + (guard.isEmpty() ? "" : "(" + guard + ") ? MISSING : ")
                        + "(Object)(" + raw + ");");
            }
        } finally {
            c.operands.pop();
        }
        if (!c.operands.isEmpty()) c.operands.peek().add(result);
        return result;
    }

    private String genExprRaw(Expr e, Set<String> requiredFields) {
        if (e == null) return "null";

        if (e instanceof FieldExpr fe) {
            requiredFields.add(fe.name);

            return "getField(data,\""
                    + escapeJava(fe.name)
                    + "\")";
        }

        if (e instanceof StringExpr se) {
            return "\"" + escapeJava(se.value) + "\"";
        }

        if (e instanceof NullExpr) return "null";

        if (e instanceof NumberExpr ne) {
            return ne.value;
        }

        if (e instanceof IntervalExpr itv) {
            return genInterval(itv.literal);
        }

        if (e instanceof AddExpr a) {
            return "add("
                    + genExpr(a.left, requiredFields)
                    + ", "
                    + genExpr(a.right, requiredFields)
                    + ")";
        }

        if (e instanceof SubExpr s) {
            return "sub("
                    + genExpr(s.left, requiredFields)
                    + ", "
                    + genExpr(s.right, requiredFields)
                    + ")";
        }

        if (e instanceof MulExpr m) {
            return "mul("
                    + genExpr(m.left, requiredFields)
                    + ", "
                    + genExpr(m.right, requiredFields)
                    + ")";
        }

        if (e instanceof DivExpr d) {
            return "div("
                    + genExpr(d.left, requiredFields)
                    + ", "
                    + genExpr(d.right, requiredFields)
                    + ")";
        }

        if (e instanceof ModExpr m) {
            return "mod("
                    + genExpr(m.left, requiredFields)
                    + ", "
                    + genExpr(m.right, requiredFields)
                    + ")";
        }

        if (e instanceof UnaryMinusExpr u) {
            if (isIntervalExpr(u.expr)) {
                return "negateInterval(" + genExpr(u.expr, requiredFields) + ")";
            }
            return "sub(0, "
                    + genExpr(u.expr, requiredFields)
                    + ")";
        }

        if (e instanceof CompareExpr ce) {
            String l = genExpr(ce.left, requiredFields);
            String r = genExpr(ce.right, requiredFields);

            if (ce.left instanceof NullExpr || ce.right instanceof NullExpr) return "false";

            if (isIntervalExpr(ce.left) || isIntervalExpr(ce.right)) {
                if (!isIntervalExpr(ce.left) || !isIntervalExpr(ce.right)) {
                    throw new IllegalStateException("Interval comparison requires two interval expressions. "
                            + "For numeric age use EXTRACT(year FROM age(...)); for an interval boundary use INTERVAL '18 years'.");
                }
                return "compareIntervalSql(" + l + ",\"" + escapeJava(ce.op) + "\"," + r + ")";
            }

            if (isTimestampExpr(ce.left) || isTimestampExpr(ce.right)) {
                return "timestampCompare(" + l + ",\"" + escapeJava(ce.op) + "\"," + r + ")";
            }

            boolean dateLike =
                    isDateLikeExpr(ce.left)
                            || isDateLikeExpr(ce.right);

            boolean numeric =
                    isNumericExpr(ce.left)
                            || isNumericExpr(ce.right)
                            || ce.op.equals(">")
                            || ce.op.equals("<")
                            || ce.op.equals(">=")
                            || ce.op.equals("<=");

            if (dateLike) {
                switch (ce.op) {
                    case "=":
                        return "dateEq(" + l + "," + r + ")";
                    case "!=":
                    case "<>":
                        return "dateNe(" + l + "," + r + ")";
                    case ">":
                        return "dateGt(" + l + "," + r + ")";
                    case "<":
                        return "dateLt(" + l + "," + r + ")";
                    case ">=":
                        return "dateGe(" + l + "," + r + ")";
                    case "<=":
                        return "dateLe(" + l + "," + r + ")";
                    default:
                        throw new IllegalStateException(
                                "Unknown op: " + ce.op);
                }
            }

            if (numeric) {
                switch (ce.op) {
                    case "=":
                        Boolean rightBoolean = booleanNumericLiteral(ce.right);
                        if (rightBoolean != null) {
                            return "numEqBoolean(" + l + "," + rightBoolean + ")";
                        }
                        Boolean leftBoolean = booleanNumericLiteral(ce.left);
                        if (leftBoolean != null) {
                            return "numEqBoolean(" + r + "," + leftBoolean + ")";
                        }
                        return "numEq(" + l + "," + r + ")";
                    case "!=":
                    case "<>":
                        return "numNe(" + l + "," + r + ")";
                    case ">":
                        return "numGt(" + l + "," + r + ")";
                    case "<":
                        return "numLt(" + l + "," + r + ")";
                    case ">=":
                        return "numGe(" + l + "," + r + ")";
                    case "<=":
                        return "numLe(" + l + "," + r + ")";
                    default:
                        throw new IllegalStateException(
                                "Unknown op: " + ce.op);
                }
            }

            switch (ce.op) {
                case "=":
                    return "java.util.Objects.equals("
                            + l + "," + r + ")";
                case "!=":
                case "<>":
                    return "(!java.util.Objects.equals("
                            + l + "," + r + "))";
                default:
                    throw new IllegalStateException(
                            "Unsupported op for strings: " + ce.op);
            }
        }

        if (e instanceof IsNullExpr ine) {
            return "isSqlNull("
                    + genExpr(ine.expr, requiredFields)
                    + ")";
        }

        if (e instanceof IsNotNullExpr inne) {
            return "(!isSqlNull("
                    + genExpr(inne.expr, requiredFields)
                    + "))";
        }

        if (e instanceof RegexpExpr re) {
            validateRegex(re.pattern);
            String value = genExpr(re.value, requiredFields);
            String pattern = genExpr(re.pattern, requiredFields);
            return "regexpSql(" + value + "," + pattern + ")";
        }

        if (e instanceof LikeExpr le) {
            String val = genExpr(le.value, requiredFields);

            return "likeSql("
                    + val
                    + ",\""
                    + escapeJava(le.pattern)
                    + "\")";
        }

        if (e instanceof NotLikeExpr nle) {
            String val = genExpr(nle.value, requiredFields);

            return "notLikeSql("
                    + val
                    + ",\""
                    + escapeJava(nle.pattern)
                    + "\")";
        }

        if (e instanceof InExpr in) {
            StringBuilder sb = new StringBuilder();

            sb.append("inSql(")
                    .append(genExpr(in.value, requiredFields));

            for (Expr option : in.options) {
                sb.append(",")
                        .append(genExpr(option, requiredFields));
            }

            sb.append(")");
            return sb.toString();
        }

        if (e instanceof NotInExpr nin) {
            StringBuilder sb = new StringBuilder();

            sb.append("notInSql(")
                    .append(genExpr(nin.value, requiredFields));

            for (Expr option : nin.options) {
                sb.append(",")
                        .append(genExpr(option, requiredFields));
            }

            sb.append(")");
            return sb.toString();
        }

        if (e instanceof BetweenExpr be) {
            String fn = (isDateLikeExpr(be.value) || isDateLikeExpr(be.from) || isDateLikeExpr(be.to))
                    ? "betweenDateSql"
                    : (isNumericExpr(be.value) || isNumericExpr(be.from) || isNumericExpr(be.to))
                    ? "betweenNumericSql" : "betweenSql";
            return fn + "("
                    + genExpr(be.value, requiredFields) + ","
                    + genExpr(be.from, requiredFields) + ","
                    + genExpr(be.to, requiredFields)
                    + ")";
        }

        if (e instanceof NotBetweenExpr nbe) {
            String fn = (isDateLikeExpr(nbe.value) || isDateLikeExpr(nbe.from) || isDateLikeExpr(nbe.to))
                    ? "notBetweenDateSql"
                    : (isNumericExpr(nbe.value) || isNumericExpr(nbe.from) || isNumericExpr(nbe.to))
                    ? "notBetweenNumericSql" : "notBetweenSql";
            return fn + "("
                    + genExpr(nbe.value, requiredFields) + ","
                    + genExpr(nbe.from, requiredFields) + ","
                    + genExpr(nbe.to, requiredFields)
                    + ")";
        }

        if (e instanceof FuncExpr f) {
            String fname = functionName(f);

            if (fname.equals("age")) {
                requireArity(f, 1, 2);
                String end = f.args.size() == 1 ? "current_date()" : genExpr(f.args.get(0), requiredFields);
                String start = genExpr(f.args.get(f.args.size() - 1), requiredFields);
                return "ageSql(" + end + "," + start + ")";
            }

            if (fname.equals("extract") || fname.equals("date_part")) {
                requireArity(f, 2, 2);
                String unit = extractUnit(f.args.get(0));
                validateExtractUnit(unit, f.args.get(1));
                return "extractSql(\"" + escapeJava(unit) + "\","
                        + genExpr(f.args.get(1), requiredFields) + ")";
            }

            if (fname.equals("to_timestamp") || fname.equals("to_date")) {
                requireArity(f, fname.equals("to_date") ? 2 : 1, 2);
                String pattern = "null";
                if (f.args.size() == 2) {
                    if (!(f.args.get(1) instanceof StringExpr mask)) {
                        throw new IllegalStateException("Function " + f.funcName + " format must be a constant string");
                    }
                    pattern = "\"" + escapeJava(timestampPattern(mask.value)) + "\"";
                }
                String call = "timestampSql(" + genExpr(f.args.get(0), requiredFields) + "," + pattern + ")";
                return fname.equals("to_date") ? "toDateOrNull(" + call + ")" : call;
            }
            if (fname.equals("regexp_replace")) {
                requireArity(f, 3, 4);
                if (f.args.size() == 4 && f.args.get(3) instanceof StringExpr flags) {
                    validateRegexpFlags(flags.value);
                }
                return "regexpReplaceSql(" + genExpr(f.args.get(0), requiredFields) + ","
                        + genExpr(f.args.get(1), requiredFields) + "," + genExpr(f.args.get(2), requiredFields)
                        + "," + (f.args.size() == 4 ? genExpr(f.args.get(3), requiredFields) : "\"\"") + ")";
            }
            if (fname.equals("btrim")) {
                requireArity(f, 1, 2);
                return "btrimSql(" + genExpr(f.args.get(0), requiredFields) + ","
                        + (f.args.size() == 2 ? genExpr(f.args.get(1), requiredFields) : "\" \"") + ")";
            }
            if (fname.equals("abs")) {
                requireArity(f, 1, 1);
                return "absSql(" + genExpr(f.args.get(0), requiredFields) + ")";
            }
            if (fname.equals("utf8_substr")) {
                requireArity(f, 2, 3);
                return "utf8Substring(" + genExpr(f.args.get(0), requiredFields) + ","
                        + genExpr(f.args.get(1), requiredFields) + ","
                        + (f.args.size() == 3 ? genExpr(f.args.get(2), requiredFields) : "2147483647") + ")";
            }

            if (fname.equals("substring")
                    || fname.equals("substr")) {
                requireArity(f, 2, 3);

                if (f.args.size() == 2) {
                    return "substringSql("
                            + genExpr(f.args.get(0), requiredFields)
                            + ","
                            + genExpr(f.args.get(1), requiredFields)
                            + ",2147483647)";
                }

                if (f.args.size() == 3) {
                    return "substringSql("
                            + genExpr(f.args.get(0), requiredFields)
                            + ","
                            + genExpr(f.args.get(1), requiredFields)
                            + ","
                            + genExpr(f.args.get(2), requiredFields)
                            + ")";
                }

                return "null";
            }

            if (fname.equals("syslib.utf8_length")
                    || fname.equals("utf8_length")
                    || fname.equals("length")) {
                requireArity(f, 1, 1);

                return "utf8Length(toStringSafe("
                        + genExpr(f.args.get(0), requiredFields)
                        + "))";
            }

            if (fname.equals("regexp_like")) {
                requireArity(f, 2, 2);
                return "regexp_like("
                        + genExpr(f.args.get(0), requiredFields)
                        + ","
                        + genExpr(f.args.get(1), requiredFields)
                        + ")";
            }

            if (fname.equals("upper")) {
                requireArity(f, 1, 1);
                String x =
                        genExpr(f.args.get(0), requiredFields);

                return "(toStringSafe("
                        + x
                        + ")==null?null:toStringSafe("
                        + x
                        + ").toUpperCase(Locale.ROOT))";
            }

            if (fname.equals("years_add")) {
                requireArity(f, 2, 2);
                return "years_add("
                        + genExpr(f.args.get(0), requiredFields)
                        + ","
                        + genExpr(f.args.get(1), requiredFields)
                        + ")";
            }

            if (fname.equals("replace")) {
                requireArity(f, 3, 3);
                return "replace("
                        + genExpr(f.args.get(0), requiredFields)
                        + ","
                        + genExpr(f.args.get(1), requiredFields)
                        + ","
                        + genExpr(f.args.get(2), requiredFields)
                        + ")";
            }

            if (fname.equals("syslib.utf8_lower")
                    || fname.equals("utf8_lower") || fname.equals("lower")) {
                requireArity(f, 1, 1);

                return "utf8_lower("
                        + genExpr(f.args.get(0), requiredFields)
                        + ")";
            }

            if (fname.equals("trim")) {
                requireArity(f, 1, 1);
                return "trim("
                        + genExpr(f.args.get(0), requiredFields)
                        + ")";
            }

            if (fname.equals("concat")) {
                requireArity(f, 1, 1000);
                StringBuilder sb =
                        new StringBuilder("concat(");

                for (int i = 0; i < f.args.size(); i++) {
                    if (i > 0) {
                        sb.append(",");
                    }

                    sb.append(
                            genExpr(
                                    f.args.get(i),
                                    requiredFields
                            )
                    );
                }

                sb.append(")");
                return sb.toString();
            }

            if (fname.equals("current_date")) {
                requireArity(f, 0, 0);
                return "current_date()";
            }

            if (fname.equals("now")) {
                requireArity(f, 0, 0);
                return "now()";
            }

            throw new IllegalStateException("Unsupported function: " + f.funcName);
        }

        if (e instanceof CastExpr c) {
            String type =
                    c.asType == null
                            ? ""
                            : c.asType.toLowerCase(Locale.ROOT);

            String inner =
                    genExpr(c.expr, requiredFields);

            if (type.equals("int")
                    || type.equals("integer")) {

                return "toIntOrNull(" + inner + ")";
            }

            if (type.equals("bigint")
                    || type.equals("long")) {

                return "toLongOrNull(" + inner + ")";
            }

            if (type.equals("double") || type.equals("float")
                    || type.equals("decimal") || type.equals("numeric")) {
                return "toDoubleOrNull(" + inner + ")";
            }

            if (type.equals("string")
                    || type.equals("varchar")
                    || type.equals("char")
                    || type.equals("text")) {

                return "castString(" + inner + ")";
            }

            if (type.equals("timestamp") || type.equals("datetime")) {
                return "toTimestampOrNull(" + inner + ")";
            }
            if (type.equals("interval")) {
                if (!isIntervalExpr(c.expr)) throw new IllegalStateException("CAST AS interval requires an interval expression");
                return inner;
            }
            if (type.equals("date")) {
                return "toDateOrNull(" + inner + ")";
            }

            return inner;
        }

        throw new IllegalStateException(
                "Unhandled expr type: " + e.getClass());
    }

    private void validateRegex(Expr expression) {
        if (!(expression instanceof StringExpr pattern)) {
            return;
        }

        try {
            Pattern.compile(pattern.value);
        } catch (java.util.regex.PatternSyntaxException e) {
            throw new IllegalStateException(
                    "Invalid regular expression: " + pattern.value,
                    e
            );
        }
    }

    /** UNKNOWN WHEN does not select a branch; unselected results are not evaluated. */
    private String genCase(CaseExpr expression, Set<String> requiredFields) {
        GenerationContext c = (GenerationContext) requiredFields;
        String result = c.next("v");
        String label = c.next("caseValue");
        c.line("Object " + result + ";");
        c.open(label + ":");
        for (CaseExpr.Branch branch : expression.branches) {
            String condition = genBool(branch.condition, c);
            c.open("if(" + condition + " == TRUE)");
            String value = genExpr(branch.result, c);
            c.line(result + " = " + value + ";");
            c.line("break " + label + ";");
            c.close();
        }
        String fallback = genExpr(expression.elseExpr, c);
        c.line(result + " = " + fallback + ";");
        c.close();
        return result;
    }

    private String escapeJava(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
